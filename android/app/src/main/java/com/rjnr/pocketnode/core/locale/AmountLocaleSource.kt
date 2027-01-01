package com.rjnr.pocketnode.core.locale

import android.content.Context
import android.content.res.Configuration
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.log.Logger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The device's amount symbols for ViewModels, which cannot read `LocalConfiguration`.
 *
 * Read from the application's `resources.configuration.locales[0]`, which holds
 * the app's own language when one is picked (the system's on Android 13+,
 * [SavedAppLanguage] below that), and refreshed by [CkbWalletApp][com.rjnr.pocketnode.CkbWalletApp] from
 * `Application.onConfigurationChanged`, so a locale change reaches a ViewModel that
 * outlives the recreated Activity. Composables read [LocalAmountLocale] instead.
 */
@Singleton
class AmountLocaleSource @Inject constructor(
    @ApplicationContext context: Context,
    private val logger: Logger,
) {
    private val _locale = MutableStateFlow(build(context.resources.configuration))
    val locale: StateFlow<AmountLocale> = _locale.asStateFlow()

    /** Rebuilds [locale] from [newConfig]; equal symbols do not re-emit. */
    fun onConfigurationChanged(newConfig: Configuration) {
        _locale.value = build(newConfig)
    }

    private fun build(configuration: Configuration): AmountLocale {
        val platform: Locale = configuration.locales[0] ?: Locale.getDefault()
        val built = platform.toAmountLocaleOrNull()
        if (built == null) {
            logger.w(TAG, "Unsupported number symbols for ${platform.toLanguageTag()}, using the fallback")
            return AmountLocale.FALLBACK
        }
        return built
    }

    private companion object {
        const val TAG = "AmountLocaleSource"
    }
}
