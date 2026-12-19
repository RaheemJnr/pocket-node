package com.rjnr.pocketnode.ui.screens.onboarding

import android.app.Application
import android.content.ComponentName
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.ui.screens.auth.NamedStringsActivity
import com.rjnr.pocketnode.ui.screens.settings.ProtectionSection
import com.rjnr.pocketnode.ui.screens.settings.SecuritySettingsUiState
import com.rjnr.pocketnode.ui.screens.settings.WalletProtectionSettings
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The screen-lock warning is shown on backup, import and Security settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "w411dp-h1000dp")
class ScreenLockWarningTest {
    private val compose = createAndroidComposeRule<NamedStringsActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val context = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(context.packageManager).addActivityIfNotPresent(ComponentName(context, NamedStringsActivity::class.java))
        }
    }).around(compose)

    // NamedStringsActivity resolves string resources to their names.
    private val key = "screen_lock_removal_warning"
    private val warning = "If you remove this phone's screen lock, Android deletes the wallet key on this phone. " +
        "Adding a new fingerprint or face can do the same. " +
        "Keep your recovery phrase safe: it is how you restore the wallet."

    @Test fun `warning copy is exact and has no em dash`() {
        val xml = java.io.File("src/main/res/values/strings.xml").readText()
        val text = Regex("""<string name="$key">(.*?)</string>""").find(xml)!!.groupValues[1].replace("\\'", "'")
        org.junit.Assert.assertEquals(warning, text)
        org.junit.Assert.assertFalse(text.contains('\u2014'))
    }

    @Test fun `backup step shows the warning`() {
        val vm = mockk<MnemonicBackupViewModel>(relaxed = true).also { every { it.uiState } returns MutableStateFlow(MnemonicBackupUiState()) }
        compose.setContent { MnemonicBackupScreen({}, {}, viewModel = vm) }
        compose.onNodeWithText(key).assertExists()
    }

    @Test fun `import screen shows the warning`() {
        val vm = mockk<MnemonicImportViewModel>(relaxed = true).also { every { it.uiState } returns MutableStateFlow(MnemonicImportUiState()) }
        compose.setContent { MnemonicImportScreen({}, {}, viewModel = vm) }
        compose.onNodeWithText(key).assertExists()
    }

    @Test fun `security settings overview shows the warning`() {
        compose.setContent {
            Column(androidx.compose.ui.Modifier.verticalScroll(rememberScrollState())) {
                WalletProtectionSettings(SecuritySettingsUiState(), {}, {}, {}, { _, _ -> }, {}, section = ProtectionSection.OVERVIEW)
            }
        }
        compose.onNodeWithText(key).assertExists()
    }
}
