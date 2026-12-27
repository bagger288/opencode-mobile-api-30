package ai.opencode.core.localization

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Process
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

/**
 * Pre-Android 13 per-app language: a saved tag wraps activity and app resources the way
 * `LocaleManager` does on Android 13+.
 */
object AppLocale {
    private const val PREFERENCES = "ai.opencode.app_language"
    private const val KEY = "tag"
    private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
    private const val LOCALE_CONFIG = "_generated_res_locale_config"

    fun selected(context: Context): Locale? {
        val tag = prefs(context).getString(KEY, null) ?: return null
        return runCatching { Locale.forLanguageTag(tag) }.getOrNull()
    }

    fun set(context: Context, locale: Locale?) {
        val prefs = prefs(context)
        if (locale == null) prefs.edit().remove(KEY).apply()
        else prefs.edit().putString(KEY, locale.toLanguageTag()).apply()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Locale.setDefault(locale ?: systemLocale())
            val app = context.applicationContext
            val configuration = Configuration(app.resources.configuration)
            if (locale == null) configuration.setLocales(Resources.getSystem().configuration.locales)
            else configuration.setLocale(locale)
            @Suppress("DEPRECATION")
            app.resources.updateConfiguration(configuration, app.resources.displayMetrics)
        }
    }

    fun applyDefault(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || Process.isIsolated()) return
        selected(context)?.let(Locale::setDefault)
    }

    fun wrap(base: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || Process.isIsolated()) return base
        val locale = selected(base) ?: return base
        val configuration = Configuration(base.resources.configuration)
        configuration.setLocale(locale)
        return base.createConfigurationContext(configuration)
    }

    fun systemLocales(): List<Locale> {
        val locales = Resources.getSystem().configuration.locales
        val list = mutableListOf<Locale>()
        for (index in 0 until locales.size()) list.add(locales.get(index))
        if (list.isEmpty()) list.add(systemLocale())
        return list
    }

    @SuppressLint("DiscouragedApi")
    fun supported(context: Context): List<Locale> {
        val resources = context.resources
        val id = resources.getIdentifier(LOCALE_CONFIG, "xml", context.packageName)
        if (id == 0) return emptyList()
        val result = mutableListOf<Locale>()
        resources.getXml(id).use { parser ->
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "locale") {
                    parser.getAttributeValue(ANDROID_NAMESPACE, "name")
                        ?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
                        ?.let(result::add)
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private fun systemLocale(): Locale = systemLocales().first()
}
