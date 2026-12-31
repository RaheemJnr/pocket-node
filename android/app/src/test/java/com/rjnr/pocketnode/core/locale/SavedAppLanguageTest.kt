package com.rjnr.pocketnode.core.locale

import android.app.Application
import android.app.LocaleManager
import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.ui.screens.settings.SavedAppLanguageStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** The app's own language below Android 13 (#704): saved, applied, and handed to the system later. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SavedAppLanguageTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var defaultLocale: Locale
    private lateinit var defaultLocales: LocaleList

    @Before fun rememberDefaults() {
        defaultLocale = Locale.getDefault()
        defaultLocales = LocaleList.getDefault()
    }

    @After fun restoreDefaults() {
        SavedAppLanguage.save(app, null)
        SavedAppLanguage.applyTo(app)
        Locale.setDefault(defaultLocale)
        LocaleList.setDefault(defaultLocales)
    }

    @Test fun `the picked language goes first and the phone's languages stay as fallbacks`() {
        val phone = LocaleList.forLanguageTags("en-US,es-ES,fr-FR")
        assertEquals("ru,en-US,es-ES,fr-FR", SavedAppLanguage.localesFor("ru", phone).toLanguageTags())
        assertEquals("es-ES,en-US,fr-FR", SavedAppLanguage.localesFor("es-ES", phone).toLanguageTags())
        assertSame(phone, SavedAppLanguage.localesFor(null, phone))
    }

    @Test fun `a pick is kept and removing it goes back to following the phone`() {
        assertNull(SavedAppLanguage.savedTag(app))
        SavedAppLanguage.save(app, "zh-Hans")
        assertEquals("zh-Hans", SavedAppLanguage.savedTag(app))
        SavedAppLanguage.save(app, null)
        assertNull(SavedAppLanguage.savedTag(app))
    }

    @Test fun `an Activity context shows the saved language`() {
        assertTrue(SavedAppLanguage.isUsed)
        assertSame("nothing saved: the base context is used as it is", app, SavedAppLanguage.wrap(app))
        SavedAppLanguage.save(app, "es")
        val wrapped = SavedAppLanguage.wrap(app)
        assertNotSame(app, wrapped)
        assertEquals("es", wrapped.resources.configuration.locales[0].language)
        assertEquals("Idioma", wrapped.getString(R.string.settings_language))
    }

    @Test fun `the application's own text and the default locale follow the saved language`() {
        val before = app.getString(R.string.settings_language)
        SavedAppLanguage.save(app, "ru")
        val applied = SavedAppLanguage.applyTo(app)
        assertEquals("ru", applied.locales[0].language)
        assertEquals("Язык", app.getString(R.string.settings_language))
        assertEquals("ru", Locale.getDefault().language)
        assertEquals("ru", LocaleList.getDefault()[0].language)

        SavedAppLanguage.save(app, null)
        SavedAppLanguage.applyTo(app)
        assertEquals("System default puts the phone's language back", before, app.getString(R.string.settings_language))
        assertFalse(Locale.getDefault().language == "ru")
    }

    @Test fun `a configuration the system delivers gets the saved language put back in front`() {
        SavedAppLanguage.save(app, "es")
        val fromSystem = Configuration(app.resources.configuration).apply { setLocales(LocaleList.forLanguageTags("en-US")) }
        val applied = SavedAppLanguage.applyTo(app, fromSystem)
        assertEquals("es", applied.locales[0].language)
        assertEquals("Idioma", app.getString(R.string.settings_language))
    }

    @Test fun `amount symbols for view models follow the saved language`() {
        SavedAppLanguage.save(app, "ru")
        SavedAppLanguage.applyTo(app)
        assertEquals(",", AmountLocaleSource(app, NoopLogger).locale.value.decimalSeparator)

        val source = AmountLocaleSource(app, NoopLogger)
        SavedAppLanguage.save(app, null)
        source.onConfigurationChanged(SavedAppLanguage.applyTo(app))
        assertEquals(".", source.locale.value.decimalSeparator)
    }

    @Test fun `the store lists the app's languages and keeps a pick`() {
        val store = SavedAppLanguageStore(app)
        assertEquals(listOf("en-US", "es", "ru", "zh-Hans"), store.supportedTags)
        assertFalse(store.recreatesActivity)
        assertNull(store.currentTag())
        store.setTag("zh-Hans")
        assertEquals("zh-Hans", store.currentTag())
        assertEquals("zh-Hans", SavedAppLanguage.savedTag(app))
        store.setTag(null)
        assertNull(store.currentTag())
    }

    @Test fun `below Android 13 nothing is handed to the system`() {
        SavedAppLanguage.save(app, "es")
        SavedAppLanguage.handOverToSystem(app)
        assertEquals("es", SavedAppLanguage.savedTag(app))
    }

    @Config(sdk = [34])
    @Test fun `after the phone moves to Android 13 the saved pick goes to the system once`() {
        assertFalse(SavedAppLanguage.isUsed)
        val manager = app.getSystemService(LocaleManager::class.java)
        SavedAppLanguage.save(app, "es")
        SavedAppLanguage.handOverToSystem(app)
        assertEquals("es", manager.applicationLocales.toLanguageTags())
        assertNull(SavedAppLanguage.savedTag(app))
        assertSame("Android 13+ applies the language itself", app, SavedAppLanguage.wrap(app))
    }

    @Config(sdk = [34])
    @Test fun `a language already set in the system wins over the saved pick`() {
        val manager = app.getSystemService(LocaleManager::class.java)
        manager.applicationLocales = LocaleList.forLanguageTags("ru")
        SavedAppLanguage.save(app, "es")
        SavedAppLanguage.handOverToSystem(app)
        assertEquals("ru", manager.applicationLocales.toLanguageTags())
        assertNull(SavedAppLanguage.savedTag(app))
        manager.applicationLocales = LocaleList.getEmptyLocaleList()
    }

    @Test fun `notification channel names follow the saved language`() {
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        val sync = com.rjnr.pocketnode.data.sync.SyncNotificationManager(app)
        val english = app.getString(R.string.sync_notification_channel_name)
        val channelId = manager.notificationChannels.single().id
        assertEquals(english, manager.getNotificationChannel(channelId).name.toString())

        SavedAppLanguage.save(app, "ru")
        SavedAppLanguage.applyTo(app)
        sync.refreshChannelLabels()

        val russian = app.getString(R.string.sync_notification_channel_name)
        assertFalse(english == russian)
        assertEquals(russian, manager.getNotificationChannel(channelId).name.toString())
    }
}
