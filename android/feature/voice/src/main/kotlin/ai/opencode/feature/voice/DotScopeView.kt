package ai.opencode.feature.voice

import ai.opencode.core.log.AppLog
import ai.opencode.core.diagnostics.PerfTrace
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import ai.opencode.core.motion.rememberReduceMotion
import ai.opencode.core.ui.OpenCodeTheme
import android.annotation.SuppressLint
import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.BitmapShader
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import android.util.Half
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Session sets it while the session is covered (a browser page, Catch Up), so every scope
 * underneath stops drawing while keeping its simulation. Covered scopes run no frame loop at all.
 */
val LocalDotScopeCovered = staticCompositionLocalOf { false }

/** Composer's dictation meter, read once per frame. */
fun interface DotScopeLevelSource {
    fun level(): Float
}

sealed interface DotScopeMode {
    /** Both traces render in your warm pearl and follow [level] (Composer's dictation levels). */
    data class Dictation(val leadingInset: Float, val trailingInset: Float, val level: DotScopeLevelSource) : DotScopeMode

    /**
     * Settings → Voice: a simulated conversation, you then the agent, while [active]; at rest
     * otherwise. No microphone or call involved.
     */
    data class Preview(val active: Boolean) : DotScopeMode
}

/**
 * The dictation bar's visual: an LED dot-matrix oscilloscope where your voice (warm
 * pearl) and the agent's (cool pearl) are two braided traces leaving phosphor trails over a
 * soft glow behind each button. In dictation mode both traces render in your warm pearl and
 * follow the dictation level. Under Reduce Motion it is the quiet state, still; in the
 * background it stops drawing.
 *
 * Android: an AGSL [RuntimeShader] ([DotScopeShaders]) drawn by a Compose [Canvas]; a
 * `withFrameNanos` loop advances the plain-object [DotScopeRenderer] (never reducer actions) only
 * while the scope is visible: not [LocalDotScopeCovered], and the lifecycle resumed. A paused scope
 * keeps its last frame and resumes with a reset clock, so it never fast-forwards. Under Reduce
 * Motion it draws one still frame whenever its inputs change. After [DotScopeRenderer.QUIET_AFTER]
 * of silence only the slow carrier moves, so it draws every other frame.
 */
@Composable
fun DotScopeView(
    mode: DotScopeMode,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val isDark = OpenCodeTheme.colors.isDark
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isCovered = LocalDotScopeCovered.current
    val scope = remember { DotScopeRenderer.make() } ?: return
    val density = LocalDensity.current.density
    var size by remember { mutableStateOf(IntSize.Zero) }
    var frame by remember { mutableIntStateOf(0) }
    val currentMode by rememberUpdatedState(mode)

    // Each mounted surface owns its configuration: apply it at draw time.
    fun configure() {
        scope.isDark = isDark
        scope.isStill = reduceMotion
        scope.mode = currentMode
    }

    val isPaused = isCovered || !lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(scope, isPaused, reduceMotion, size, density, if (reduceMotion) mode else Unit, isDark) {
        if (size.width <= 0 || size.height <= 0) return@LaunchedEffect
        if (isPaused) return@LaunchedEffect
        scope.resetClock()
        if (reduceMotion) {
            // Still: draw only when something changes.
            configure()
            if (scope.render(nowSeconds = System.nanoTime() / 1e9, pixelWidth = size.width, pixelHeight = size.height, scale = density)) frame++
            return@LaunchedEffect
        }
        var frames = 0L
        while (true) {
            val nanos = withFrameNanos { it }
            frames++
            if (!DotScopeRenderer.drawsFrame(isQuiet = scope.isQuiet, frame = frames)) continue
            configure()
            if (scope.render(nowSeconds = nanos / 1e9, pixelWidth = size.width, pixelHeight = size.height, scale = density)) frame++
        }
    }

    Canvas(
        modifier
            .onSizeChanged { size = it }
            .clearAndSetSemantics {},
    ) {
        @Suppress("UNUSED_EXPRESSION") frame
        scope.drawFrame(this)
    }
}

/** The pearl palette shared by the dot scopes, `AgentActivityOrb` and Catch Up's drift field. */
object DotScopePalette {
    /** Dark-mode cool pearl base and core shared by the dot scopes and `AgentActivityOrb`. */
    val coolPearlDarkBase = floatArrayOf(0.70f, 0.75f, 0.84f)
    val coolPearlDarkCore = floatArrayOf(0.92f, 0.95f, 1.0f)

    data class Pearl(val you: FloatArray, val youCore: FloatArray, val agent: FloatArray, val agentCore: FloatArray)

    /** The pearl palette: warm for you, cool for the agent; cores are where a trace burns brightest. */
    fun pearlPalette(dark: Boolean): Pearl = if (dark) {
        Pearl(
            floatArrayOf(0.86f, 0.83f, 0.77f, 1f),
            floatArrayOf(0.98f, 0.96f, 0.92f, 1f),
            floatArrayOf(coolPearlDarkBase[0], coolPearlDarkBase[1], coolPearlDarkBase[2], 1f),
            floatArrayOf(coolPearlDarkCore[0], coolPearlDarkCore[1], coolPearlDarkCore[2], 1f),
        )
    } else {
        Pearl(
            floatArrayOf(0.62f, 0.53f, 0.40f, 1f),
            floatArrayOf(0.47f, 0.38f, 0.26f, 1f),
            floatArrayOf(0.40f, 0.47f, 0.58f, 1f),
            floatArrayOf(0.24f, 0.31f, 0.43f, 1f),
        )
    }
}

/**
 * Steps the scope's simulation at a fixed rate and draws the lit grid. A plain object, one per
 * mounted scope. Configuration and publication are main thread only; simulation and half-float
 * packing run on Default. The mutex covers both, so frames never advance the simulation or reuse
 * its buffer concurrently.
 */
class DotScopeRenderer private constructor() {
    private var simulation = DotScopeSimulation()
    private var lastFrame: Double? = null
    private val frameMutex = Mutex()
    private var clockGeneration = 0L // Main thread; snapshotted with each request.
    private var simulatedGeneration = -1L // Worker, under frameMutex.

    /** Dictation's window eases to new insets as the bar's buttons come and go. */
    private var insets: ScopeVector2? = null

    var mode: DotScopeMode = DotScopeMode.Preview(active = false)
    var isDark = true
    var isStill = false

    /** When a voice was last above [QUIET_LEVEL]. Worker, under frameMutex. */
    private var lastHeard = Double.NEGATIVE_INFINITY

    /** Nothing on screen moves faster than a slow breath: half the frame rate draws the same picture. */
    @Volatile
    var isQuiet = false
        private set

    private var gpu: DotScopeGpu? = null
    private var grid: DotScopeGrid? = null
    private var field = FloatArray(0)
    private var bitmap: Bitmap? = null
    private var pixels: ByteBuffer? = null

    /** The shader brush once a frame has been drawn into it. */
    var brush: ShaderBrush? = null
        private set

    private var cpuGrid: DotScopeGrid? = null
    private var cpuLive = 0f
    private var cpuGlowX = 0f
    private var cpuGlowY = 0f
    private var cpuBreath = 0f
    private var cpuIsDark = true
    private var cpuIsDictation = false
    private var cpuWindow = FloatArray(4)
    private var cpuPalette: DotScopePalette.Pearl? = null
    private var cpuBaseBitmap: Bitmap? = null
    private var cpuBaseKey: CpuBaseKey? = null
    private val cpuPaint = Paint().apply { isAntiAlias = true }

    /** After a pause the scope resumes where it was instead of fast-forwarding. */
    fun resetClock() {
        clockGeneration++
    }

    private fun prepareGrid(pixelWidth: Int, pixelHeight: Int, scale: Float): DotScopeGrid? {
        if (pixelWidth < 1 || pixelHeight < 1 || scale <= 0f) return null
        val next = DotScopeGrid(pixelWidth = pixelWidth, pixelHeight = pixelHeight, scale = scale, requestedPitch = 3.5f)
        if (next != grid) {
            grid = next
            field = FloatArray(max(1, next.count) * 4)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val texture = createBitmap(next.columns, next.rows, Bitmap.Config.RGBA_F16, hasAlpha = true, colorSpace = ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
                bitmap = texture
                pixels = ByteBuffer.allocateDirect(next.columns * next.rows * 8).order(ByteOrder.nativeOrder())
            } else {
                bitmap = null
                pixels = null
            }
            cpuBaseKey = null
        }
        return grid
    }

    internal data class FrameState(
        val live: Float, val glow: ScopeVector2, val breath: Float, val insets: ScopeVector2?,
    )

    /** One awaited request per display frame, not a queue of work that can outlive its view. */
    suspend fun render(nowSeconds: Double, pixelWidth: Int, pixelHeight: Int, scale: Float): Boolean {
        // Snapshot this surface before waiting for the previous frame. No worker reads Compose
        // state, a level source, or mutable main-thread configuration.
        val mode = mode
        val isStill = isStill
        val isDark = isDark
        val generation = clockGeneration
        val snapshot = if (isStill) VoiceAudioLevels.Snapshot(0f, 0f) else when (mode) {
            is DotScopeMode.Dictation -> mode.level.level().let { VoiceAudioLevels.Snapshot(it, it * 0.85f) }
            is DotScopeMode.Preview -> (if (mode.active) previewLevels(nowSeconds) else 0f to 0f)
                .let { VoiceAudioLevels.Snapshot(it.first, it.second) }
        }
        return frameMutex.withLock {
            if (generation != clockGeneration) return@withLock false
            val grid = prepareGrid(pixelWidth, pixelHeight, scale) ?: return@withLock false
            val state = withContext(Dispatchers.Default) {
                PerfTrace.section("dot_scope_compute") {
                    if (simulatedGeneration != generation) {
                        lastFrame = null
                        simulatedGeneration = generation
                    }
                    simulate(grid, nowSeconds, mode, isStill, snapshot)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) pack(grid)
                    FrameState(simulation.live, simulation.glow, simulation.breath, insets)
                }
            }
            // Cancellation of the owning LaunchedEffect prevents publication on return from
            // withContext. A handoff/reset also rejects an old surface's completed frame.
            if (generation != clockGeneration) return@withLock false
            PerfTrace.section("dot_scope_publish") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val gpu = gpu ?: DotScopeGpu().also { gpu = it }
                    brush = gpu.publish(
                        checkNotNull(bitmap), checkNotNull(pixels), grid, mode, isDark, state,
                    )
                } else {
                    brush = null
                    publishCpu(grid, mode, isDark, state)
                }
            }
            true
        }
    }

    private data class CpuBaseKey(
        val grid: DotScopeGrid,
        val dark: Boolean,
        val dictation: Boolean,
        val window: List<Int>,
    )

    private fun publishCpu(grid: DotScopeGrid, mode: DotScopeMode, isDark: Boolean, state: FrameState) {
        cpuGrid = grid
        cpuLive = state.live
        cpuGlowX = state.glow.x
        cpuGlowY = state.glow.y
        cpuBreath = state.breath
        cpuIsDark = isDark
        cpuIsDictation = mode is DotScopeMode.Dictation
        cpuPalette = DotScopePalette.pearlPalette(isDark)
        val eased = if (mode is DotScopeMode.Dictation) (state.insets ?: ScopeVector2(mode.leadingInset, mode.trailingInset)) else null
        cpuWindow = when (mode) {
            is DotScopeMode.Preview -> floatArrayOf(DotScopeSimulation.windowInset, DotScopeSimulation.windowFade, 0f, 0f)
            is DotScopeMode.Dictation -> floatArrayOf(eased!!.x, 24f, eased.y, 0f)
        }
    }

    fun drawFrame(scope: DrawScope) {
        val b = brush
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && b != null) {
            scope.drawRect(b)
        } else {
            drawCpu(scope)
        }
    }

    private fun drawCpu(scope: DrawScope) {
        val grid = cpuGrid ?: return
        val palette = cpuPalette ?: return
        val pixelWidth = (grid.width * grid.scale).roundToInt()
        val pixelHeight = (grid.height * grid.scale).roundToInt()
        if (pixelWidth < 1 || pixelHeight < 1) return
        val key = CpuBaseKey(
            grid, cpuIsDark, cpuIsDictation,
            listOf(
                (cpuWindow[0] * 4f).toInt(), (cpuWindow[1] * 4f).toInt(),
                (cpuWindow[2] * 4f).toInt(),
            ),
        )
        if (key != cpuBaseKey || cpuBaseBitmap?.width != pixelWidth || cpuBaseBitmap?.height != pixelHeight) {
            val bitmap = if (cpuBaseBitmap?.width == pixelWidth && cpuBaseBitmap?.height == pixelHeight) cpuBaseBitmap!! else Bitmap.createBitmap(pixelWidth, pixelHeight, Bitmap.Config.ARGB_8888)
            cpuBaseBitmap = bitmap
            bitmap.eraseColor(0)
            paintBaseCpu(android.graphics.Canvas(bitmap), grid, palette, cpuWindow)
            cpuBaseKey = key
        }
        val base = cpuBaseBitmap ?: return
        scope.drawIntoCanvas { canvas ->
            val nc = canvas.nativeCanvas
            paintGlowCpu(nc, grid, palette)
            cpuPaint.shader = null
            cpuPaint.color = android.graphics.Color.WHITE
            cpuPaint.alpha = ((0.5f + 0.5f * cpuLive).coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)
            nc.drawBitmap(base, 0f, 0f, cpuPaint)
            cpuPaint.alpha = 255
            paintLitCpu(nc, grid, palette)
        }
    }

    private fun paintBaseCpu(canvas: android.graphics.Canvas, grid: DotScopeGrid, palette: DotScopePalette.Pearl, window: FloatArray) {
        val paint = cpuPaint
        val H = grid.height
        val W = grid.width
        val r = min(H * 0.5f, grid.height * 0.5f)
        val pitch = grid.pitch
        val scale = grid.scale
        val dark = cpuIsDark
        val a0Base = if (dark) 0.06f else 0.075f
        val rad = 0.25f * pitch * 0.85f
        for (row in 0 until grid.rows) {
            for (col in 0 until grid.columns) {
                val cx = grid.originX + (col + 0.5f) * pitch
                val cy = grid.originY + (row + 0.5f) * pitch
                val ptX = cx / scale
                val ptY = cy / scale
                val cap = capsuleCap(ptX, ptY, W, H, r)
                val mask = smoothstep(2f, 6.5f, cap)
                val win = scopeWindow(ptX, ptY, H, W, window)
                val yn = kotlin.math.abs(ptY - H * 0.5f) / (H * 0.5f)
                val topFade = 1f - 0.7f * smoothstep(0.35f, 0.95f, yn)
                val alpha = a0Base * topFade * mask * win
                if (alpha <= 0.004f) continue
                val side = 1f - smoothstep(0.42f, 0.58f, ptX / W)
                val c = mix3(palette.agent, palette.you, side)
                paint.color = android.graphics.Color.rgb(channel(c[0]), channel(c[1]), channel(c[2]))
                paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, max(rad, 0.5f), paint)
            }
        }
        paint.alpha = 255
    }

    private fun paintGlowCpu(canvas: android.graphics.Canvas, grid: DotScopeGrid, palette: DotScopePalette.Pearl) {
        val H = grid.height
        val W = grid.width
        val r = H * 0.5f
        val scale = grid.scale
        val dark = cpuIsDark
        val rest = 0.05f * (0.6f + 0.4f * cpuBreath) * cpuLive
        val peak = (if (dark) 0.3f else 0.19f) * 0.55f
        val gy = cpuGlowY + rest
        val gx = cpuGlowX + rest
        val yCenter = r * scale
        val heightPx = (grid.height * scale).toInt().coerceAtLeast(1)
        if (gx > 0.01f) drawGlowLobe(canvas, palette.you, palette.youCore, 28f * scale, yCenter, W, r, gx, scale, peak, dark, heightPx)
        if (gy > 0.01f) drawGlowLobe(canvas, palette.agent, palette.agentCore, (W - 28f) * scale, yCenter, W, r, gy, scale, peak, dark, heightPx)
    }

    private fun drawGlowLobe(
        canvas: android.graphics.Canvas,
        base: FloatArray,
        core: FloatArray,
        centerX: Float,
        centerY: Float,
        W: Float,
        r: Float,
        g: Float,
        scale: Float,
        peak: Float,
        dark: Boolean,
        heightPx: Int,
    ) {
        val s = 34f + 36f * g
        val sy = 0.42f * r * (0.85f + 0.15f * g)
        val mixT = 0.5f
        var cr = base[0] + (core[0] - base[0]) * mixT
        var cg = base[1] + (core[1] - base[1]) * mixT
        var cb = base[2] + (core[2] - base[2]) * mixT
        if (!dark) {
            cr = cr * 1.3f; cg = cg * 1.3f; cb = cb * 1.3f
            cr = saturate(cr * 1.3f); cg = saturate(cg * 1.3f); cb = saturate(cb * 1.3f)
        } else {
            cr = saturate(cr * 1.5f); cg = saturate(cg * 1.5f); cb = saturate(cb * 1.5f)
        }
        val a = (min(1f, g) * peak * cpuLive).coerceIn(0f, 1f)
        if (a <= 0.002f) return
        val paint = Paint().apply { isAntiAlias = true }
        val center = android.graphics.Color.argb((a * 255f).toInt().coerceIn(0, 255), channel(cr), channel(cg), channel(cb))
        val edge = android.graphics.Color.argb(0, channel(cr), channel(cg), channel(cb))
        paint.shader = RadialGradient(0f, 0f, 3f, intArrayOf(center, edge), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.scale((s * scale / 3f), (sy * scale / 3f))
        canvas.drawCircle(0f, 0f, 3f, paint)
        canvas.restore()
    }

    private fun paintLitCpu(canvas: android.graphics.Canvas, grid: DotScopeGrid, palette: DotScopePalette.Pearl) {
        val paint = cpuPaint
        val pitch = grid.pitch
        val scale = grid.scale
        val H = grid.height
        val W = grid.width
        val r = H * 0.5f
        val dark = cpuIsDark
        val a0Base = if (dark) 0.06f else 0.075f
        val top = if (dark) 0.96f else 1.0f
        val expBase = if (dark) 0.9f else 0.75f
        val you = palette.you
        val youCore = palette.youCore
        val agent = if (cpuIsDictation) palette.you else palette.agent
        val agentCore = if (cpuIsDictation) palette.youCore else palette.agentCore
        val cols = grid.columns
        for (row in 0 until grid.rows) {
            for (col in 0 until cols) {
                val i = (row * cols + col) * 4
                val iu = field[i]
                val ia = field[i + 1]
                val tot = iu + ia
                if (tot < 0.008f) continue
                val fresh = field[i + 2]
                val cx = grid.originX + (col + 0.5f) * pitch
                val cy = grid.originY + (row + 0.5f) * pitch
                val ptX = cx / scale
                val ptY = cy / scale
                val cap = capsuleCap(ptX, ptY, W, H, r)
                val mask = smoothstep(2f, 6.5f, cap)
                val win = scopeWindow(ptX, ptY, H, W, cpuWindow)
                val vis = mask * win * cpuLive
                if (vis <= 0.004f) continue
                val P = (1f - (1f - min(iu, 1f)) * (1f - min(ia, 1f))).coerceIn(0f, 1f)
                val ratio = iu / max(tot, 1e-4f)
                val yn = kotlin.math.abs(ptY - r) / r
                val a0 = a0Base * (1f - 0.7f * smoothstep(0.35f, 0.95f, yn))
                val alpha = a0 + (top - a0) * max(P, 1e-5f).pow(expBase * mixF(1.4f, 1f, fresh))
                val blur = 1f - win
                val rad = (0.25f + 0.17f * max(P, 1e-5f).pow(0.6f)) *
                    mixF(1f, mixF(0.82f, 1f, fresh), smoothstep(0.03f, 0.2f, P)) * pitch * (1f + 0.35f * blur)
                val core = (P * P * 1.1f).coerceIn(0f, 0.9f) * mixF(0.3f, 1f, fresh)
                val cyCol = mix3(you, youCore, core)
                val caCol = mix3(agent, agentCore, core)
                val side = 1f - smoothstep(0.42f, 0.58f, ptX / W)
                val own = mixF(side, ratio, smoothstep(0.02f, 0.12f, tot))
                val col = FloatArray(3) { c ->
                    val mixed = mixF(caCol[c], cyCol[c], own) + (cyCol[c] - caCol[c]) * (own - 0.5f) * 0.4f
                    mixed.coerceIn(0f, 1f)
                }
                paint.color = android.graphics.Color.rgb(channel(col[0]), channel(col[1]), channel(col[2]))
                paint.alpha = (alpha * vis * 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, max(rad, 0.5f), paint)
                if (P > 0.08f) {
                    val halo = 0.22f * P * P * vis
                    paint.alpha = (halo * 255f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(cx, cy, rad + pitch * 0.45f, paint)
                }
            }
        }
        paint.alpha = 255
    }

    private fun capsuleCap(ptX: Float, ptY: Float, W: Float, H: Float, r: Float): Float {
        val curve = cpuWindow // only used for shape? bar.w is 0
        val capEnd = max(kotlin.math.abs(ptX - W * 0.5f) - (W * 0.5f - r), 0f)
        val dy = ptY - r
        return r - kotlin.math.sqrt(capEnd * capEnd + dy * dy)
    }

    private fun scopeWindow(x: Float, y: Float, H: Float, W: Float, window: FloatArray): Float {
        val r = min(H * 0.5f, H * 0.5f)
        val dy = max(kotlin.math.abs(y - H * 0.5f) - (H * 0.5f - r), 0f)
        val rim = r - kotlin.math.sqrt(max(r * r - dy * dy, 0f))
        val leftInset = window[0]
        val rightInset = if (window[2] > 0f) window[2] else window[0]
        val rightFade = max(window[1], 1f)
        val leftFade = rightFade
        val tL = ((x - leftInset) / leftFade).coerceIn(0f, 1f)
        val tR = (((W - x) - rightInset) / rightFade).coerceIn(0f, 1f)
        val t = min(tL, tR)
        return t * t * (3f - 2f * t)
    }

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun mixF(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun mix3(a: FloatArray, b: FloatArray, t: Float): FloatArray =
        floatArrayOf(mixF(a[0], b[0], t), mixF(a[1], b[1], t), mixF(a[2], b[2], t))

    private fun channel(x: Float): Int = (x.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)

    private fun saturate(x: Float): Float = x.coerceIn(0f, 1f)

    private fun simulate(
        grid: DotScopeGrid, nowSeconds: Double, mode: DotScopeMode, isStill: Boolean,
        snapshot: VoiceAudioLevels.Snapshot,
    ) {
        val target = when (mode) {
            is DotScopeMode.Preview -> ScopeVector2(DotScopeSimulation.windowInset, DotScopeSimulation.windowInset)
            is DotScopeMode.Dictation -> ScopeVector2(mode.leadingInset, mode.trailingInset)
        }
        if (isStill) {
            val connected = when (mode) {
                is DotScopeMode.Preview -> mode.active
                is DotScopeMode.Dictation -> true
            }
            simulation = DotScopeSimulation.still(connected)
            isQuiet = true
            insets = target
            simulation.windowInsets = target
        } else {
            val rawElapsed = (nowSeconds - (lastFrame ?: nowSeconds)).coerceIn(0.0, 0.1)
            // Real time here.
            val elapsed = rawElapsed
            lastFrame = nowSeconds
            val eased = insets?.let {
                val k = min(1f, elapsed.toFloat() * 12)
                ScopeVector2(it.x + (target.x - it.x) * k, it.y + (target.y - it.y) * k)
            } ?: target
            insets = eased
            simulation.windowInsets = eased
            val loudest: Float
            when (mode) {
                is DotScopeMode.Dictation -> {
                    loudest = snapshot.user
                    simulation.advance(elapsed, you = snapshot.user, agent = snapshot.assistant, connected = true)
                }
                is DotScopeMode.Preview -> {
                    val carrier = if (mode.active) 1f else 0f
                    // Connecting or disconnecting eases the carrier in and out.
                    loudest = if (abs(simulation.live - carrier) > 0.01f) 1f else max(snapshot.user, snapshot.assistant)
                    simulation.advance(elapsed, you = snapshot.user, agent = snapshot.assistant, connected = mode.active)
                }
            }
            if (loudest > QUIET_LEVEL) lastHeard = nowSeconds
            isQuiet = isQuiet(lastHeard = lastHeard, now = nowSeconds)
        }
        simulation.render(grid, field)
    }

    // The texture holds raw half-float bits (`Half.toHalf` → `putShort`), read by the shader as data.
    @SuppressLint("HalfFloat")
    private fun pack(grid: DotScopeGrid) {
        val buffer = pixels ?: return
        buffer.clear()
        val one = Half.toHalf(1f)
        for (n in 0 until grid.count) {
            val i = n * 4
            buffer.putShort(Half.toHalf(field[i]))
            buffer.putShort(Half.toHalf(field[i + 1]))
            buffer.putShort(Half.toHalf(field[i + 2]))
            buffer.putShort(one)
        }
        buffer.rewind()
    }

    companion object {
        /**
         * Builds the shader once off the main thread, so the first scope (a held mic's bar) appears
         * at once. Android compiles AGSL lazily per program; this warms the process's shader cache,
         * at most once a launch.
         */
        fun prepare() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            if (prepared) return
            prepared = true
            Thread { runCatching { DotScopeGpu.warm() } }.start()
        }

        @Volatile
        private var prepared = false

        const val QUIET_LEVEL = 0.02f

        /** Long enough for the last syllable's trails to fade. */
        const val QUIET_AFTER = 1.5

        /** Silent long enough that only the slow carrier moves. */
        fun isQuiet(lastHeard: Double, now: Double): Boolean = now - lastHeard > QUIET_AFTER

        /** Whether display frame [frame] draws: all of them, or every other one while quiet. */
        fun drawsFrame(isQuiet: Boolean, frame: Long): Boolean = !isQuiet || frame % 2 == 0L

        fun make(): DotScopeRenderer? = runCatching { DotScopeRenderer() }
            .onFailure { AppLog.voice.error("dot_scope_shader_failed type=${it.javaClass.simpleName}") }
            .getOrNull()

        /**
         * A 6.4 s exchange: you speak, a beat, the agent answers, a beat. Each voice is a
         * syllable-paced envelope, like speech rather than a tone.
         */
        fun previewLevels(time: Double): Pair<Float, Float> {
            val cycle = time % 6.4
            fun turn(start: Double, length: Double, seed: Double): Float {
                val t = cycle - start
                if (t <= 0 || t >= length) return 0f
                val edge = min(1.0, min(t / 0.25, (length - t) / 0.35))
                val syllables = abs(sin(time * 8.3 + seed)) * (0.55 + 0.45 * abs(sin(time * 3.1 + seed * 2)))
                return (edge * (0.18 + 0.62 * syllables)).toFloat()
            }
            return turn(0.2, 2.3, 0.7) to turn(2.9, 3.0, 2.1)
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class DotScopeGpu {
    private val shader = RuntimeShader(DotScopeShaders.dotScopeFragment)
    private var publishedBitmap: Bitmap? = null
    private var brush: ShaderBrush? = null

    fun publish(
        bitmap: Bitmap,
        pixels: ByteBuffer,
        grid: DotScopeGrid,
        mode: DotScopeMode,
        isDark: Boolean,
        state: DotScopeRenderer.FrameState,
    ): ShaderBrush {
        bitmap.copyPixelsFromBuffer(pixels)
        if (bitmap !== publishedBitmap) {
            val input = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                .apply { filterMode = BitmapShader.FILTER_MODE_NEAREST }
            shader.setInputBuffer("field", input)
            publishedBitmap = bitmap
        }
        val palette = DotScopePalette.pearlPalette(isDark)
        val isDictation: Boolean
        val window: FloatArray
        val bar = floatArrayOf(0f, grid.width, 0f, 0f)
        val shape = floatArrayOf(grid.height / 2, 0f, 0f, 0f)
        when (mode) {
            is DotScopeMode.Preview -> {
                isDictation = false
                window = floatArrayOf(DotScopeSimulation.windowInset, DotScopeSimulation.windowFade, 0f, 0f)
            }
            is DotScopeMode.Dictation -> {
                isDictation = true
                val eased = state.insets ?: ScopeVector2(mode.leadingInset, mode.trailingInset)
                window = floatArrayOf(eased.x, 24f, eased.y, 0f)
            }
        }
        val glow = state.glow
        shader.setFloatUniform("grid", grid.pitch, grid.columns.toFloat(), grid.rows.toFloat(), grid.scale)
        shader.setFloatUniform("origin", grid.originX, grid.originY, grid.width, grid.height)
        shader.setFloatUniform("state", state.live, if (isDark) 1f else 0f, 1f, 1f)
        shader.setFloatUniform("window", window)
        shader.setFloatUniform("glow", glow.x, glow.y, state.breath, state.live)
        shader.setFloatUniform("you", palette.you)
        shader.setFloatUniform("youCore", palette.youCore)
        shader.setFloatUniform("agent", if (isDictation) palette.you else palette.agent)
        shader.setFloatUniform("agentCore", if (isDictation) palette.youCore else palette.agentCore)
        shader.setFloatUniform("bar", bar)
        shader.setFloatUniform("shape", shape)
        if (brush == null) brush = ShaderBrush(shader)
        return brush!!
    }

    companion object {
        fun warm() {
            RuntimeShader(DotScopeShaders.dotScopeFragment)
        }
    }
}
