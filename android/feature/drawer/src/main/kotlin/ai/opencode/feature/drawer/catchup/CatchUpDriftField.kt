package ai.opencode.feature.drawer.catchup

import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeTheme
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * The calm dot-matrix Drift field behind the Catch Up stack that blooms as the last card goes, an
 * AGSL [RuntimeShader]. Reduce Motion holds one still frame; the field pauses while the screen
 * isn't resumed. Draw it edge to edge: the stage centre comes from the system-bar and cutout insets
 * plus the header and footer.
 */
@Composable
fun CatchUpDriftFieldView(isFinished: Boolean, modifier: Modifier = Modifier) {
    val isStill = rememberReduceMotion() || rememberTouchExplorationEnabled()
    val isDark = OpenCodeTheme.colors.isDark
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isPaused = !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val density = LocalDensity.current
    val insets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val safeTop = insets.getTop(density)
    val safeBottom = insets.getBottom(density)

    val renderer = remember { CatchUpDriftRenderer() }
    var finishStart by remember { mutableStateOf<Double?>(null) }
    val now = remember { mutableDoubleStateOf(CatchUpDriftRenderer.clock()) }

    LaunchedEffect(isFinished) {
        finishStart = if (isFinished) CatchUpDriftRenderer.clock() else null
    }
    LaunchedEffect(isStill, isPaused) {
        if (isStill || isPaused) return@LaunchedEffect
        // A slow drift: 30 frames a second look the same as 60, so the field redraws only every
        // other frame or so (a little early, so 60 Hz lands on every second).
        val frameSeconds = 1.0 / CatchUpDriftRenderer.FRAMES_PER_SECOND
        while (true) {
            withFrameNanos { frameNanos ->
                val time = frameNanos / 1e9
                if (time - now.doubleValue >= frameSeconds - FRAME_SLACK_SECONDS) now.doubleValue = time
            }
        }
    }

    Canvas(modifier.clearAndSetSemantics {}) {
        renderer.draw(
            scope = this,
            widthPx = size.width,
            heightPx = size.height,
            scale = density.density,
            now = now.doubleValue,
            finishStart = finishStart,
            isFinished = isFinished,
            isStill = isStill,
            isDark = isDark,
            safeTopPx = safeTop.toFloat(),
            safeBottomPx = safeBottom.toFloat(),
        )
    }
}

private const val FRAME_SLACK_SECONDS = 0.002


@Composable
internal fun rememberTouchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        if (manager == null) return@DisposableEffect onDispose {}
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        enabled = manager.isTouchExplorationEnabled
        manager.addTouchExplorationStateChangeListener(listener)
        onDispose { manager.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}
/** Owns the shader and its uniforms. */
internal class CatchUpDriftRenderer {
    private var gpu: CatchUpDriftGpu? = null
    private var cpuBitmap: Bitmap? = null
    private var cpuKey: CpuKey? = null
    private val cpuPaint = Paint()
    private val startTime = clock()

    fun draw(
        scope: DrawScope,
        widthPx: Float,
        heightPx: Float,
        scale: Float,
        now: Double,
        finishStart: Double?,
        isFinished: Boolean,
        isStill: Boolean,
        isDark: Boolean,
        safeTopPx: Float,
        safeBottomPx: Float,
    ) {
        if (widthPx < 1 || heightPx < 1 || scale <= 0) return
        val widthPt = widthPx / scale
        val heightPt = heightPx / scale
        val cols = floor(widthPt / PITCH_PT)
        val rows = floor(heightPt / PITCH_PT)
        val originXPt = (widthPt - cols * PITCH_PT) * 0.5f
        val originYPt = (heightPt - rows * PITCH_PT) * 0.5f

        val time = if (isStill) STILL_TIME else max(0.0, now - startTime).toFloat()
        val level: Float
        val swell: Float
        val finishTime: Float
        if (isFinished) {
            if (isStill) {
                level = FINISH_LEVEL
                swell = 0.65f
                finishTime = 0.6f
            } else {
                val tf = max(0.0, now - (finishStart ?: now)).toFloat()
                val k = min(1f, tf / 0.65f)
                val smooth = k * k * (3 - 2 * k)
                level = STACK_LEVEL + (FINISH_LEVEL - STACK_LEVEL) * smooth
                swell = min(1f, tf / 0.55f)
                finishTime = tf
            }
        } else {
            level = STACK_LEVEL
            swell = 0f
            finishTime = -1f
        }

        val stageTop = safeTopPx / scale + CatchUpMetrics.headerHeight.value
        val stageBottom = heightPt - (safeBottomPx / scale + CatchUpMetrics.footerHeight.value)
        val centreX = widthPt * 0.5f
        val centreY = (stageTop + stageBottom) * 0.5f
        val palette = if (isDark) DARK else LIGHT

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val gpu = gpu ?: CatchUpDriftGpu().also { gpu = it }
            gpu.draw(
                scope, PITCH_PT * scale, cols, rows, scale,
                originXPt * scale, originYPt * scale, heightPx, isDark,
                time, level, swell, finishTime, centreX, centreY, palette,
            )
        } else {
            drawCpu(
                scope, widthPx, heightPx, scale, cols, rows, originXPt, originYPt,
                time, level, swell, finishTime, centreX, centreY, isDark, palette,
            )
        }
    }

    private data class CpuKey(
        val width: Int,
        val height: Int,
        val scale: Float,
        val cols: Int,
        val rows: Int,
        val dark: Boolean,
        val timeBucket: Long,
        val levelQ: Int,
        val swellQ: Int,
        val finishQ: Int,
    )

    private fun drawCpu(
        scope: DrawScope,
        widthPx: Float,
        heightPx: Float,
        scale: Float,
        cols: Float,
        rows: Float,
        originXPt: Float,
        originYPt: Float,
        time: Float,
        level: Float,
        swell: Float,
        finishTime: Float,
        centreX: Float,
        centreY: Float,
        isDark: Boolean,
        palette: FloatArray,
    ) {
        val w = widthPx.toInt().coerceAtLeast(1)
        val h = heightPx.toInt().coerceAtLeast(1)
        val key = CpuKey(
            width = w,
            height = h,
            scale = scale,
            cols = cols.toInt(),
            rows = rows.toInt(),
            dark = isDark,
            timeBucket = floor(time * 10f).toLong(),
            levelQ = (level * 500f).toInt(),
            swellQ = (swell * 500f).toInt(),
            finishQ = (finishTime * 30f).toInt(),
        )
        if (key != cpuKey || cpuBitmap == null) {
            val existing = cpuBitmap
            val bitmap = if (existing?.width == w && existing.height == h) existing else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            cpuBitmap = bitmap
            bitmap.eraseColor(0)
            val canvas = android.graphics.Canvas(bitmap)
            paintCpu(canvas, scale, cols, rows, originXPt, originYPt, time, level, swell, finishTime, centreX, centreY, isDark, palette)
            cpuKey = key
        }
        val bitmap = cpuBitmap ?: return
        scope.drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawBitmap(bitmap, 0f, 0f, cpuPaint)
        }
    }

    private fun paintCpu(
        canvas: android.graphics.Canvas,
        scale: Float,
        cols: Float,
        rows: Float,
        originXPt: Float,
        originYPt: Float,
        time: Float,
        level: Float,
        swell: Float,
        finishTime: Float,
        centreX: Float,
        centreY: Float,
        isDark: Boolean,
        palette: FloatArray,
    ) {
        val pitch = PITCH_PT * scale * CPU_PITCH_FACTOR
        val usedCols = floor(cols / CPU_PITCH_FACTOR).toInt()
        val usedRows = floor(rows / CPU_PITCH_FACTOR).toInt()
        val originX = originXPt * scale + (PITCH_PT * scale * (CPU_PITCH_FACTOR - 1f)) * 0.5f
        val originY = originYPt * scale + (PITCH_PT * scale * (CPU_PITCH_FACTOR - 1f)) * 0.5f
        val breath = 0.5f + 0.5f * sin(6.2831853f * time / 3.8f)
        val clearStrength = if (finishTime < 0f) 0f else (finishTime / 0.3f).coerceIn(0f, 1f)
        val a0 = if (isDark) 0.022f else 0.032f
        val top = if (isDark) 0.36f else 0.40f
        val expBase = if (isDark) 1.05f else 0.95f
        val you = FloatArray(3) { palette[it] }
        val youCore = FloatArray(3) { palette[3 + it] }
        val agent = FloatArray(3) { palette[6 + it] }
        val agentCore = FloatArray(3) { palette[9 + it] }
        val paint = cpuPaint
        paint.isAntiAlias = true
        for (cellY in 0 until usedRows) {
            for (cellX in 0 until usedCols) {
                val ctrX = originX + (cellX + 0.5f) * pitch
                val ctrY = originY + (cellY + 0.5f) * pitch
                val ptX = ctrX / scale - centreX
                val ptY = ctrY / scale - centreY
                val dist = kotlin.math.sqrt(ptX * ptX + ptY * ptY)
                val qx = ptX / 105f + 3.7f
                val qy = ptY / 105f + 1.9f
                val wx = fbm(qx, qy + time * 0.04f)
                val wy = fbm(qx + 5.2f, qy - time * 0.035f)
                val n = fbm(qx + 1.4f * wx + time * 0.045f, qy + 1.4f * wy - time * 0.025f)
                var intensity = 0.05f + 0.28f * max(n, 0f) * max(n, 0f) * (0.85f + 0.15f * breath)
                val pulse = swell * (0.55f + 0.45f * breath) * kotlin.math.exp(-dist * dist / (2f * 195f * 195f))
                intensity += 0.24f * pulse
                val ex = ptX / (82f + 32f)
                val ey = ptY / (42f + 24f)
                val e = kotlin.math.sqrt(ex * ex + ey * ey)
                val clearing = mixF(1f, mixF(0.55f, 1f, smoothstep(0.45f, 1.15f, e)), clearStrength)
                val p = (intensity * level * clearing).coerceIn(0f, 1f)
                val ratio = mixF(wx, 0.68f, (pulse * 0.8f).coerceIn(0f, 0.55f)).coerceIn(0f, 1f)
                val alpha = a0 + (top - a0) * max(p, 1e-5f).pow(expBase)
                val rad = (0.24f + 0.13f * max(p, 1e-5f).pow(0.65f)) * pitch
                val core = (p * p * 1.1f).coerceIn(0f, 0.9f) * 0.5f
                val cy0 = mix3(you, youCore, core)
                val ca0 = mix3(agent, agentCore, core)
                val col = mix3(ca0, cy0, ratio)
                paint.color = android.graphics.Color.rgb(
                    (col[0] * 255f).toInt().coerceIn(0, 255),
                    (col[1] * 255f).toInt().coerceIn(0, 255),
                    (col[2] * 255f).toInt().coerceIn(0, 255),
                )
                paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(ctrX, ctrY, max(rad, 0.5f), paint)
            }
        }
        paint.alpha = 255
    }

    companion object {
        private const val CPU_PITCH_FACTOR = 2f

        private fun fract(x: Float): Float = x - floor(x)
        private fun hash(x: Float, y: Float): Float = fract(sin(x * 127.1f + y * 311.7f) * 43758.5453f)
        private fun noise(x: Float, y: Float): Float {
            val ix = floor(x)
            val iy = floor(y)
            val fx = x - ix
            val fy = y - iy
            val ux = fx * fx * (3f - 2f * fx)
            val uy = fy * fy * (3f - 2f * fy)
            val a = hash(ix, iy)
            val b = hash(ix + 1f, iy)
            val c = hash(ix, iy + 1f)
            val d = hash(ix + 1f, iy + 1f)
            return mixF(mixF(a, b, ux), mixF(c, d, ux), uy)
        }
        private fun fbm(x: Float, y: Float): Float =
            0.62f * noise(x, y) + 0.38f * noise(x * 2.03f + 7.1f, y * 2.03f + 7.1f)
        private fun mixF(a: Float, b: Float, t: Float): Float = a + (b - a) * t
        private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }
        private fun mix3(a: FloatArray, b: FloatArray, t: Float): FloatArray =
            floatArrayOf(mixF(a[0], b[0], t), mixF(a[1], b[1], t), mixF(a[2], b[2], t))

        /**
         * The field drifts over seconds, so it's drawn 30 times a second. Android draws it at the
         * screen's own density: a [RuntimeShader] brush has no cheaper lower-resolution target
         * short of an offscreen hardware renderer.
         */
        const val FRAMES_PER_SECOND = 30
        const val STACK_LEVEL = 0.28f
        const val FINISH_LEVEL = 0.56f
        const val STILL_TIME = 1.3f
        const val PITCH_PT = 3.5f

        /** The frame clock's base (`System.nanoTime`) in seconds. */
        fun clock(): Double = System.nanoTime() / 1e9

        /** Warm for you, cool for the agent (base, core). */
        val DARK = floatArrayOf(
            0.86f, 0.83f, 0.77f, 0.98f, 0.96f, 0.92f,
            0.70f, 0.75f, 0.84f, 0.92f, 0.95f, 1.0f,
        )
        val LIGHT = floatArrayOf(
            0.62f, 0.53f, 0.40f, 0.47f, 0.38f, 0.26f,
            0.40f, 0.47f, 0.58f, 0.24f, 0.31f, 0.43f,
        )

        /** `catchUpDriftFragment` (DotScopeShaders.metal), line for line in AGSL. */
        val SHADER = """
            uniform float4 grid;    // pitch (px), columns, rows, scale (px per pt)
            uniform float4 origin;  // first cell (px), view height (px), dark (0 or 1)
            uniform float4 look;    // time (s), level (0…1), swell (0…1), finish time (s, -1 before)
            uniform float4 centre;  // stage centre (pt.x, pt.y), title half-size (pt.w, pt.h)
            uniform float4 you;
            uniform float4 youCore;
            uniform float4 agent;
            uniform float4 agentCore;

            float driftHash(float2 p) {
              return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453);
            }

            float driftNoise(float2 p) {
              float2 i = floor(p);
              float2 f = fract(p);
              float2 u = f * f * (3.0 - 2.0 * f);
              float a = driftHash(i);
              float b = driftHash(i + float2(1.0, 0.0));
              float c = driftHash(i + float2(0.0, 1.0));
              float d = driftHash(i + float2(1.0, 1.0));
              return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
            }

            float driftFbm(float2 p) {
              return 0.62 * driftNoise(p) + 0.38 * driftNoise(p * 2.03 + 7.1);
            }

            half4 main(float2 position) {
              float pitch = grid.x;
              float cols = grid.y;
              float rows = grid.z;
              float sc = grid.w;
              float2 g = (position - origin.xy) / pitch;
              float2 cell = floor(g);
              if (cell.x < 0.0 || cell.y < 0.0 || cell.x >= cols || cell.y >= rows) return half4(0.0);
              float2 ctr = origin.xy + (cell + 0.5) * pitch;
              float d = length(position - ctr);
              if (d > (look.w < 0.0 ? 0.36 : 0.52) * pitch + 0.5) return half4(0.0);
              bool dark = origin.w > 0.5;

              float2 pt = ctr / sc - centre.xy;
              float dist = length(pt);
              float t = look.x;
              float level = look.y;
              float swell = look.z;
              float tf = look.w;
              float breath = 0.5 + 0.5 * sin(6.2831853 * t / 3.8);

              // Offset from (0, 0) so the stage centre never sits in sin(0) = 0's trough.
              float2 q = pt / 105.0 + float2(3.7, 1.9);
              float2 w = float2(driftFbm(q + float2(0.0, t * 0.04)), driftFbm(q + float2(5.2, -t * 0.035)));
              float n = driftFbm(q + 1.4 * w + float2(t * 0.045, -t * 0.025));
              float I = 0.05 + 0.28 * pow(max(n, 0.0), 2.0) * (0.85 + 0.15 * breath);

              // A calm, gently pulsating radial aura on the All Caught Up screen.
              float pulse = swell * (0.55 + 0.45 * breath) * exp(-dist * dist / (2.0 * 195.0 * 195.0));
              I += 0.24 * pulse;

              float clearStrength = tf < 0.0 ? 0.0 : clamp(tf / 0.3, 0.0, 1.0);
              float e = length(pt / (centre.zw + float2(32.0, 24.0)));
              float clearing = mix(1.0, mix(0.55, 1.0, smoothstep(0.45, 1.15, e)), clearStrength);
              float P = clamp(I * level * clearing, 0.0, 1.0);
              float ratio = clamp(mix(w.x, 0.68, clamp(pulse * 0.8, 0.0, 0.55)), 0.0, 1.0);

              float a0 = dark ? 0.022 : 0.032;
              float top = dark ? 0.36 : 0.40;
              float alpha = a0 + (top - a0) * pow(max(P, 1e-5), dark ? 1.05 : 0.95);
              float rad = (0.24 + 0.13 * pow(max(P, 1e-5), 0.65)) * pitch;
              float cov = clamp((rad - d) + 0.5, 0.0, 1.0);
              float halo = 0.10 * P * P * exp(-max(d - rad, 0.0) / (0.12 * pitch)) * (1.0 - cov);
              alpha = alpha * cov + halo;

              float core = clamp(P * P * 1.1, 0.0, 0.9) * 0.5;
              float3 cy = mix(you.rgb, youCore.rgb, core);
              float3 ca = mix(agent.rgb, agentCore.rgb, core);
              float3 col = clamp(mix(ca, cy, ratio), 0.0, 1.0);
              return half4(half3(col * alpha), half(alpha));
            }
        """.trimIndent()
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class CatchUpDriftGpu {
    private val shader = RuntimeShader(CatchUpDriftRenderer.SHADER)
    private val brush = ShaderBrush(shader)

    fun draw(
        scope: DrawScope,
        pitch: Float,
        cols: Float,
        rows: Float,
        scale: Float,
        originX: Float,
        originY: Float,
        heightPx: Float,
        isDark: Boolean,
        time: Float,
        level: Float,
        swell: Float,
        finishTime: Float,
        centreX: Float,
        centreY: Float,
        palette: FloatArray,
    ) {
        shader.setFloatUniform("grid", pitch, cols, rows, scale)
        shader.setFloatUniform("origin", originX, originY, heightPx, if (isDark) 1f else 0f)
        shader.setFloatUniform("look", time, level, swell, finishTime)
        shader.setFloatUniform("centre", centreX, centreY, 82f, 42f)
        shader.setFloatUniform("you", palette[0], palette[1], palette[2], 1f)
        shader.setFloatUniform("youCore", palette[3], palette[4], palette[5], 1f)
        shader.setFloatUniform("agent", palette[6], palette[7], palette[8], 1f)
        shader.setFloatUniform("agentCore", palette[9], palette[10], palette[11], 1f)
        scope.drawRect(brush)
    }
}
