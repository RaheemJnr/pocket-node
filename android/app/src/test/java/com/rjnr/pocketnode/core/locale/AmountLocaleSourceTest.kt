package com.rjnr.pocketnode.core.locale

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class AmountLocaleSourceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    @Config(qualifiers = "es-rES")
    fun `source reads the configuration's first locale`() {
        val source = AmountLocaleSource(context, NoopLogger)
        assertEquals(",", source.locale.value.decimalSeparator)
        assertEquals(".", source.locale.value.groupingSeparator)
    }

    @Test
    fun `source defaults to en-US symbols under the default qualifiers`() {
        val source = AmountLocaleSource(context, NoopLogger)
        assertEquals(".", source.locale.value.decimalSeparator)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun `a configuration change rebuilds the locale`() {
        val source = AmountLocaleSource(context, NoopLogger)
        val ru = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList(Locale.forLanguageTag("ru-RU")))
        }
        source.onConfigurationChanged(ru)
        assertEquals(",", source.locale.value.decimalSeparator)
        assertEquals(Locale.forLanguageTag("ru-RU").toAmountLocale(), source.locale.value)
    }
}
