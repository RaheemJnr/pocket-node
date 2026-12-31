package com.rjnr.pocketnode.core.locale

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * The app's own language on Android 8 to 12 (#704), where the system has no
 * per-app language. The app keeps the picked tag and puts it in front of the
 * phone's languages: for the Activity through [wrap], for everything that
 * reads the application's resources (ViewModels, the sync notification, the
 * amount symbols) through [applyTo].
 *
 * Android 13 and newer keep the choice in the system. [handOverToSystem] moves
 * a saved choice there once, after the phone itself was updated.
 */
object SavedAppLanguage {
    private const val PREFS = "app_language"
    private const val KEY_TAG = "tag"

    /** True where the app has to apply the language itself. */
    val isUsed: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU

    /** The saved BCP 47 tag, or null when the app follows the phone. */
    fun savedTag(context: Context): String? =
        prefs(context).getString(KEY_TAG, null)?.takeIf { it.isNotBlank() }

    /** Saves [tag] before returning, so a process death right after a pick keeps it. */
    fun save(context: Context, tag: String?) {
        prefs(context).edit().apply { if (tag == null) remove(KEY_TAG) else putString(KEY_TAG, tag) }.commit()
    }

    /** [tag] first, then the phone's own languages as fallbacks. With no tag, the phone's list. */
    internal fun localesFor(tag: String?, phone: LocaleList): LocaleList {
        if (tag == null) return phone
        val picked = Locale.forLanguageTag(tag)
        val rest = (0 until phone.size()).map { phone[it] }.filter { it != picked }
        return LocaleList(picked, *rest.toTypedArray())
    }

    /** The context an Activity attaches to: [base] itself unless a language is saved. */
    fun wrap(base: Context): Context {
        if (!isUsed) return base
        val tag = savedTag(base) ?: return base
        val config = Configuration(base.resources.configuration)
        config.setLocales(localesFor(tag, phoneLocales()))
        return base.createConfigurationContext(config)
    }

    /**
     * Puts the saved language into the application's resources and the process
     * default locale, starting from [from] (the configuration the system just
     * delivered) or the current one. Returns the configuration now in use.
     *
     * A system configuration change puts the phone's languages back, so
     * `Application.onConfigurationChanged` calls this again. With nothing saved
     * it restores the phone's list, which is how "System default" takes effect.
     */
    fun applyTo(app: Application, from: Configuration? = null): Configuration {
        val current = from ?: app.resources.configuration
        if (!isUsed) return current
        val locales = localesFor(savedTag(app), phoneLocales())
        val config = Configuration(current)
        config.setLocales(locales)
        @Suppress("DEPRECATION") // No replacement updates the application's own resources in place.
        app.resources.updateConfiguration(config, app.resources.displayMetrics)
        // Android may move the best language the app has to the front of the
        // list, so everything below uses what it actually applied.
        val applied = Configuration(app.resources.configuration)
        Locale.setDefault(applied.locales[0])
        LocaleList.setDefault(applied.locales)
        return applied
    }

    /**
     * Android 13+: a choice saved while the phone ran Android 12 or older moves
     * to the system's per-app language, unless one is already set there, and
     * the saved copy is removed so this runs once.
     */
    fun handOverToSystem(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val tag = savedTag(context) ?: return
        val manager = context.getSystemService(LocaleManager::class.java)
        if (manager.applicationLocales.isEmpty) manager.applicationLocales = LocaleList.forLanguageTags(tag)
        save(context, null)
    }

    /** The phone's own language list, which no per-app change touches. */
    private fun phoneLocales(): LocaleList = Resources.getSystem().configuration.locales

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/** The application, told when the saved language changed so it can re-apply it. */
interface AppLanguageHost {
    fun onAppLanguageChanged()
}
