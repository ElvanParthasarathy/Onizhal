package dev.andreyneto.camerinha

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

/** Persists and applies Onizhal's UI language: "" (system default), "en" (English), or "ta" (தமிழ்). */
object LocaleHelper {
    private const val PREFS = "onizhal_prefs"
    private const val KEY_LANG = "lang"

    fun get(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LANG, "").orEmpty()

    fun set(context: Context, code: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_LANG, code).apply()
    }

    fun wrap(base: Context): Context {
        val code = get(base)
        if (code.isBlank()) return base
        val locale = Locale.forLanguageTag(code)
        Locale.setDefault(locale)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        return base.createConfigurationContext(cfg)
    }
}
