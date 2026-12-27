package com.rjnr.pocketnode.ui.screens.settings

import android.app.Application
import android.app.LocaleManager
import android.content.ComponentName
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.ui.screens.auth.NamedStringsActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

/** The Settings language option (#704): names, tag matching, the system store, the row and the list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, qualifiers = "w411dp-h1000dp")
class AppLanguageTest {
    private val compose = createAndroidComposeRule<NamedStringsActivity>()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, NamedStringsActivity::class.java))
        }
    }).around(compose)

    private val supported = listOf("en-US", "es", "ru", "zh-Hans")

    @Test fun `a language is named in that language, without the country`() {
        assertEquals("English", languageOwnName("en-US"))
        assertEquals("Español", languageOwnName("es"))
        assertEquals("Русский", languageOwnName("ru"))
        assertEquals("简体中文", languageOwnName("zh-Hans"))
    }

    @Test fun `a fuller tag from the system page maps to the supported tag`() {
        assertEquals("es", matchSupportedTag(Locale.forLanguageTag("es-ES"), supported))
        assertEquals("zh-Hans", matchSupportedTag(Locale.forLanguageTag("zh-Hans-CN"), supported))
        assertEquals("en-US", matchSupportedTag(Locale.forLanguageTag("en-GB"), supported))
        assertEquals("ru", matchSupportedTag(Locale.forLanguageTag("ru"), supported))
    }

    @Test fun `a language the app has no translation for matches nothing`() {
        assertNull(matchSupportedTag(Locale.forLanguageTag("fr-FR"), supported))
        assertNull(matchSupportedTag(Locale.forLanguageTag("zh-Hant-TW"), supported))
    }

    @Test fun `the picker drops the debug pseudo-locales and keeps one order`() {
        assertEquals(supported, pickerTags(listOf("zh-Hans", "en-US", "ru", "en-XA", "ar-XB", "es")))
    }

    @Test fun `the system store keeps the pick and goes back to following the phone`() {
        val store = SystemAppLanguageStore(context)
        assertNull(store.currentTag())
        store.setTag("es")
        assertEquals("es", context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags())
        assertEquals("es", store.currentTag())
        store.setTag(null)
        assertNull(store.currentTag())
    }

    @Test fun `the list marks the language in use and reports a pick`() {
        val picks = mutableListOf<String?>()
        compose.setContent { AppLanguageChoices(supported, "ru") { picks += it } }
        compose.onNodeWithTag("settings.language.ru").assertIsSelected()
        compose.onNodeWithTag("settings.language.es").assertIsNotSelected()
        // One selectable target per row: the radio inside is not a second one.
        compose.onAllNodes(isSelectable(), useUnmergedTree = true).assertCountEquals(supported.size + 1)
        compose.onNodeWithText("Español").performClick()
        compose.onNodeWithTag("settings.language.system").performClick()
        assertEquals(listOf("es", null), picks)
    }

    @Test fun `Settings shows the Language row only where the phone supports it`() {
        var summary: String? = null
        val opened = mutableListOf<String>()
        compose.setContent {
            SettingsScreenUI(remember { SnackbarHostState() }, {}, SettingsViewModel.UiState(), {}, LocalContext.current,
                showSyncDialog = {}, requestNetworkSwitch = {}, showThemeDialog = {},
                languageSummary = summary, showLanguageSheet = { opened += "language" })
        }
        compose.onNodeWithText("settings_language").assertDoesNotExist()
        summary = "Español"
        compose.activityRule.scenario.recreate()
        compose.setContent {
            SettingsScreenUI(remember { SnackbarHostState() }, {}, SettingsViewModel.UiState(), {}, LocalContext.current,
                showSyncDialog = {}, requestNetworkSwitch = {}, showThemeDialog = {},
                languageSummary = summary, showLanguageSheet = { opened += "language" })
        }
        compose.onNodeWithText("Español").assertExists()
        compose.onNodeWithText("settings_language").performClick()
        assertEquals(listOf("language"), opened)
    }
}
