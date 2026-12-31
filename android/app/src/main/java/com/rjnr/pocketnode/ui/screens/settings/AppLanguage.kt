package com.rjnr.pocketnode.ui.screens.settings

import android.app.LocaleConfig
import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.locale.AppLanguageHost
import com.rjnr.pocketnode.core.locale.SavedAppLanguage
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

/**
 * The app's own language choice (#704). A null tag means "follow the phone".
 *
 * The language list is the one the build generates for the system's per-app
 * language page (generateLocaleConfig in app/build.gradle.kts), so the picker
 * and the system page can never disagree.
 */
interface AppLanguageStore {
    /** BCP 47 tags the app is translated into, in the picker's order. */
    val supportedTags: List<String>

    /** The tag the user picked, or null when the app follows the phone. */
    fun currentTag(): String?

    /** Applies [tag] now; null goes back to following the phone. */
    fun setTag(tag: String?)

    /** True when the system recreates the activity after a pick; false when the caller has to. */
    val recreatesActivity: Boolean
}

/** Android 13+: the system keeps the choice, across restarts and app updates. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class SystemAppLanguageStore(private val context: Context) : AppLanguageStore {
    private val manager get() = context.getSystemService(LocaleManager::class.java)

    override val supportedTags: List<String>
        get() {
            val locales = LocaleConfig(context).supportedLocales ?: return emptyList()
            return pickerTags((0 until locales.size()).map { locales[it].toLanguageTag() })
        }

    override fun currentTag(): String? {
        val picked = manager.applicationLocales
        if (picked.isEmpty) return null
        return matchSupportedTag(picked[0], supportedTags) ?: picked[0].toLanguageTag()
    }

    override fun setTag(tag: String?) {
        manager.applicationLocales = if (tag == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
    }

    override val recreatesActivity: Boolean get() = true
}

/**
 * Android 8 to 12: the system has no per-app language, so the app keeps the
 * choice ([SavedAppLanguage]) and applies it itself. The choice survives
 * restarts and app updates like any other preference.
 */
class SavedAppLanguageStore(private val context: Context) : AppLanguageStore {
    override val supportedTags: List<String> get() = pickerTags(generatedLocaleTags(context))

    override fun currentTag(): String? {
        val saved = SavedAppLanguage.savedTag(context) ?: return null
        return matchSupportedTag(Locale.forLanguageTag(saved), supportedTags) ?: saved
    }

    override fun setTag(tag: String?) {
        SavedAppLanguage.save(context, tag)
        (context.applicationContext as? AppLanguageHost)?.onAppLanguageChanged()
    }

    override val recreatesActivity: Boolean get() = false
}

/**
 * The tags in the locale list the build generates (generateLocaleConfig), read
 * from the resource itself: `LocaleConfig` only exists on Android 13+.
 */
internal fun generatedLocaleTags(context: Context): List<String> {
    val tags = mutableListOf<String>()
    val parser = context.resources.getXml(R.xml._generated_res_locale_config)
    try {
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "locale") {
                parser.getAttributeValue(ANDROID_NAMESPACE, "name")?.let(tags::add)
            }
        }
    } finally {
        parser.close()
    }
    return tags
}

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"

/**
 * The tags the picker offers, in one fixed order (by tag: English, Spanish,
 * Russian, Chinese). Debug builds also generate the two pseudo-locales used
 * for layout testing (en-XA, ar-XB); those are not languages to offer.
 */
internal fun pickerTags(generated: List<String>): List<String> =
    generated.filterNot { Locale.forLanguageTag(it).country in PSEUDO_LOCALE_REGIONS }.distinct().sorted()

private val PSEUDO_LOCALE_REGIONS = setOf("XA", "XB")

/** The store for this phone: the system's on Android 13+, the app's own below that. */
fun appLanguageStore(context: Context): AppLanguageStore =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) SystemAppLanguageStore(context.applicationContext)
    else SavedAppLanguageStore(context.applicationContext)

/**
 * The supported tag that [picked] belongs to. The system page can hand back a
 * fuller tag than the list holds ("es-ES" for "es", "zh-Hans-CN" for "zh-Hans").
 */
internal fun matchSupportedTag(picked: Locale, supportedTags: List<String>): String? {
    val exact = picked.toLanguageTag()
    supportedTags.firstOrNull { it.equals(exact, ignoreCase = true) }?.let { return it }
    return supportedTags.firstOrNull { tag ->
        val supported = Locale.forLanguageTag(tag)
        supported.language == picked.language &&
            (supported.script.isEmpty() || picked.script.isEmpty() || supported.script == picked.script)
    }
}

/**
 * A language's name written in that language: "English", "Español", "Русский",
 * "简体中文". The country is dropped; a script is kept, because it tells two
 * written forms of one language apart.
 */
internal fun languageOwnName(tag: String): String {
    val locale = Locale.forLanguageTag(tag)
    val name = if (locale.script.isEmpty()) {
        locale.getDisplayLanguage(locale)
    } else {
        val scripted = Locale.Builder().setLanguage(locale.language).setScript(locale.script).build()
        runCatching {
            android.icu.text.LocaleDisplayNames
                .getInstance(android.icu.util.ULocale.forLocale(scripted), android.icu.text.LocaleDisplayNames.DialectHandling.DIALECT_NAMES)
                .localeDisplayName(scripted)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: scripted.getDisplayName(scripted)
    }
    return name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }.ifBlank { tag }
}

/** The radio list inside the language sheet: "System default", then each language in its own name. */
@Composable
internal fun AppLanguageChoices(supportedTags: List<String>, currentTag: String?, onPick: (String?) -> Unit) {
    Column {
        (listOf<String?>(null) + supportedTags).forEach { tag ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings.language.${tag ?: "system"}")
                    // One target per language: the row carries the label and the selected state.
                    .selectable(selected = currentTag == tag, role = Role.RadioButton) { onPick(tag) }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = currentTag == tag, onClick = null)
                Spacer(Modifier.width(8.dp))
                Text(tag?.let(::languageOwnName) ?: stringResource(R.string.settings_system_default))
            }
        }
    }
}
