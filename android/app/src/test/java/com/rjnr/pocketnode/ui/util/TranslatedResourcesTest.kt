package com.rjnr.pocketnode.ui.util

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Spanish, Russian and Simplified Chinese: every translatable English string
 * and plural exists in each language, resolves through the real resource
 * tables, and formats with arguments of the English types (a translation that
 * turns `%1$s` into `%1$d`, or names an argument English never passes, throws
 * here). Pinned lines per language make a silent fallback to English fail.
 */
@RunWith(RobolectricTestRunner::class)
class TranslatedResourcesTest {

    private val languages = mapOf("es" to "es", "ru" to "ru", "zh-Hans" to "b+zh+Hans")

    private val resDir: File = listOf("src/main/res", "app/src/main/res").map { File(it) }.first { it.isDirectory }

    /** name -> element of every translatable string or plural in [dir]. */
    private fun entries(dir: String): Map<String, Element> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(resDir, "$dir/strings.xml"))
        val out = linkedMapOf<String, Element>()
        val nodes = doc.documentElement.childNodes
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            if (el.getAttribute("translatable") == "false") continue
            if (el.tagName == "string" || el.tagName == "plurals" || el.tagName == "string-array") {
                out[el.getAttribute("name")] = el
            }
        }
        return out
    }

    private val english = entries("values")

    private val specifier = Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?([a-zA-Z%])""")

    /** Sample arguments of the types the English names, by position. */
    private fun sampleArgs(englishText: String): Array<Any> {
        val types = sortedMapOf<Int, Char>()
        var next = 1
        specifier.findAll(englishText).forEach { m ->
            val conversion = m.groupValues[2][0]
            if (conversion == '%') return@forEach
            val index = m.groupValues[1].toIntOrNull() ?: next
            next = index + 1
            types[index] = conversion
        }
        if (types.isEmpty()) return emptyArray()
        return Array(types.lastKey()) { i ->
            when (types[i + 1]) {
                'd' -> 7
                'f' -> 1.5
                else -> "X${i + 1}"
            }
        }
    }

    private fun context(qualifier: String): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val tag = if (qualifier == "b+zh+Hans") "zh-Hans" else qualifier
        val config = Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
        return base.createConfigurationContext(config)
    }

    private val counts = listOf(0, 1, 2, 3, 4, 5, 11, 12, 21, 22, 25, 101, 1_000_000)

    @Test
    fun `each language translates exactly the translatable English`() {
        languages.forEach { (language, qualifier) ->
            val translated = entries("values-$qualifier")
            assertEquals("$language: missing", emptySet<String>(), english.keys - translated.keys)
            assertEquals("$language: extra", emptySet<String>(), translated.keys - english.keys)
        }
    }

    /** The arguments a format names, as (position, conversion), `%%` left out. */
    private fun arguments(text: String): Set<Pair<Int, Char>> {
        var next = 1
        return specifier.findAll(text).mapNotNull { m ->
            val conversion = m.groupValues[2][0]
            if (conversion == '%') return@mapNotNull null
            val index = m.groupValues[1].toIntOrNull() ?: next
            next = index + 1
            index to conversion
        }.toSet()
    }

    private fun Element.quantities(): Map<String, String> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()
            .associate { it.getAttribute("quantity") to it.textContent }

    /** CLDR plural categories each language must give. */
    private val requiredQuantities = mapOf(
        "es" to setOf("one", "many", "other"),
        "ru" to setOf("one", "few", "many", "other"),
        "zh-Hans" to setOf("other"),
    )

    /** Translations allowed to read exactly as the English (brands, technical strings). None today. */
    private val identicalAllowed = emptySet<String>()

    /** Every problem with [language]'s translations, one line each. */
    private fun problems(language: String, translated: Map<String, Element>): List<String> {
        val out = mutableListOf<String>()
        english.forEach { (name, en) ->
            val tr = translated[name] ?: return@forEach
            if (en.getAttribute("formatted") == "false") return@forEach
            when (en.tagName) {
                "string" -> {
                    if (arguments(tr.textContent) != arguments(en.textContent)) {
                        out += "$language $name: arguments ${arguments(tr.textContent)} where English has ${arguments(en.textContent)}"
                    }
                    if (en.textContent.length > 25 && tr.textContent == en.textContent && name !in identicalAllowed) {
                        out += "$language $name: identical to the English"
                    }
                }
                "plurals" -> {
                    val forms = tr.quantities()
                    val missing = requiredQuantities.getValue(language) - forms.keys
                    if (missing.isNotEmpty()) out += "$language $name: plural quantities missing ${missing.sorted()}"
                    val want = arguments(en.quantities().getValue("other"))
                    forms.forEach { (quantity, text) ->
                        if (arguments(text) != want) out += "$language $name.$quantity: arguments ${arguments(text)} where English has $want"
                    }
                }
            }
        }
        return out
    }

    @Test
    fun `each translation names the English arguments, gives its plural forms and is translated`() {
        val found = languages.flatMap { (language, qualifier) -> problems(language, entries("values-$qualifier")) }
        assertEquals(found.joinToString("\n"), emptyList<String>(), found)
    }

    @Test
    fun `the checks catch a dropped argument, a missing plural form and an English copy`() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
        fun string(name: String, text: String) = doc.createElement("string").apply { setAttribute("name", name); textContent = text }
        fun plurals(name: String, vararg forms: Pair<String, String>) = doc.createElement("plurals").apply {
            setAttribute("name", name)
            forms.forEach { (q, t) -> appendChild(doc.createElement("item").apply { setAttribute("quantity", q); textContent = t }) }
        }
        val englishFee = english.getValue("dao_error_withdraw_fee_insufficient_amounts").textContent
        val broken = mapOf(
            "dao_error_withdraw_fee_insufficient_amounts" to string("dao_error_withdraw_fee_insufficient_amounts", "Tienes %1\$s CKB."),
            "send_review_recipient_count" to plurals("send_review_recipient_count", "one" to "%d адрес", "many" to "%d адресов", "other" to "%d адреса"),
            "forgot_pin_body" to string("forgot_pin_body", english.getValue("forgot_pin_body").textContent),
        )
        val found = problems("ru", broken)
        assertTrue(englishFee, found.any { it.startsWith("ru dao_error_withdraw_fee_insufficient_amounts: arguments") })
        assertTrue(found.toString(), found.any { it == "ru send_review_recipient_count: plural quantities missing [few]" })
        assertTrue(found.toString(), found.any { it == "ru forgot_pin_body: identical to the English" })
        assertEquals(found.toString(), 3, found.size)
    }

    @Test
    fun `every string and plural resolves and formats in each language`() {
        val res = ApplicationProvider.getApplicationContext<Context>().resources
        languages.forEach { (language, qualifier) ->
            val r = context(qualifier).resources
            var formatted = 0
            english.forEach { (name, el) ->
                when (el.tagName) {
                    "string" -> {
                        val id = res.getIdentifier(name, "string", "com.rjnr.pocketnode")
                        assertTrue("$name has no id", id != 0)
                        val args = sampleArgs(el.textContent)
                        val text = if (args.isEmpty() || el.getAttribute("formatted") == "false") {
                            r.getString(id)
                        } else {
                            formatted++
                            runCatching { r.getString(id, *args) }
                                .getOrElse { throw AssertionError("$language $name: ${it.message}", it) }
                        }
                        if (el.textContent.isNotEmpty()) assertTrue("$language $name is empty", text.isNotBlank())
                        assertTrue("$language $name has an em dash", '\u2014' !in text)
                    }
                    "plurals" -> {
                        val id = res.getIdentifier(name, "plurals", "com.rjnr.pocketnode")
                        assertTrue("$name has no id", id != 0)
                        val other = (0 until el.childNodes.length).map { el.childNodes.item(it) }
                            .filterIsInstance<Element>().first { it.getAttribute("quantity") == "other" }.textContent
                        counts.forEach { n ->
                            val args = sampleArgs(other).also { if (it.isNotEmpty() && it[0] is Int) it[0] = n }
                            formatted++
                            val text = runCatching { r.getQuantityString(id, n, *args) }
                                .getOrElse { throw AssertionError("$language $name ($n): ${it.message}", it) }
                            assertTrue("$language $name ($n) is empty", text.isNotBlank())
                        }
                    }
                }
            }
            assertTrue("$language: the formatting ran", formatted > 500)
        }
    }

    private fun string(qualifier: String, id: Int, vararg args: Any) = context(qualifier).resources.getString(id, *args)

    private fun plural(qualifier: String, id: Int, n: Int) = context(qualifier).resources.getQuantityString(id, n, n)

    @Test
    fun `spanish reads as spanish`() {
        assertEquals(
            "Al restablecer se borrarán todas las billeteras, claves y cachés guardadas en este dispositivo. " +
                "Después, la única forma de recuperar el acceso es tu frase de recuperación de 12 o 24 palabras.",
            string("es", R.string.forgot_pin_body),
        )
        assertEquals("Queda 1 intento", plural("es", R.plurals.pin_entry_attempts_remaining, 1))
        assertEquals("Quedan 3 intentos", plural("es", R.plurals.pin_entry_attempts_remaining, 3))
        assertEquals(
            "No hay suficientes CKB fuera de tus depósitos para pagar la comisión de red. " +
                "Tienes 1.5 CKB disponibles; la comisión es de 0.001 CKB.",
            string("es", R.string.dao_error_withdraw_fee_insufficient_amounts, "1.5", "0.001"),
        )
    }

    @Test
    fun `russian reads as russian with its plural forms`() {
        assertEquals(
            "Сброс сотрёт все кошельки, ключи и кеш на этом устройстве. " +
                "Восстановить доступ после этого можно только с помощью фразы восстановления из 12 или 24 слов.",
            string("ru", R.string.forgot_pin_body),
        )
        assertEquals("Осталась 1 попытка", plural("ru", R.plurals.pin_entry_attempts_remaining, 1))
        assertEquals("Осталось 3 попытки", plural("ru", R.plurals.pin_entry_attempts_remaining, 3))
        assertEquals("Осталось 5 попыток", plural("ru", R.plurals.pin_entry_attempts_remaining, 5))
        assertEquals("Осталась 21 попытка", plural("ru", R.plurals.pin_entry_attempts_remaining, 21))
        assertEquals(
            "Недостаточно CKB вне ваших депозитов для оплаты сетевой комиссии. Доступно: 1.5 CKB; комиссия: 0.001 CKB.",
            string("ru", R.string.dao_error_withdraw_fee_insufficient_amounts, "1.5", "0.001"),
        )
    }

    @Test
    fun `simplified chinese reads as simplified chinese`() {
        assertEquals(
            "重置将抹掉此设备上存储的所有钱包、密钥和缓存。之后恢复访问的唯一方式是您的 12 或 24 个单词的助记词。",
            string("b+zh+Hans", R.string.forgot_pin_body),
        )
        assertEquals("还剩 1 次尝试机会", plural("b+zh+Hans", R.plurals.pin_entry_attempts_remaining, 1))
        assertEquals("还剩 3 次尝试机会", plural("b+zh+Hans", R.plurals.pin_entry_attempts_remaining, 3))
        assertEquals(
            "存款之外的 CKB 不足以支付网络手续费。您可用 1.5 CKB；手续费为 0.001 CKB。",
            string("b+zh+Hans", R.string.dao_error_withdraw_fee_insufficient_amounts, "1.5", "0.001"),
        )
    }

    @Test
    fun `english stays the default`() {
        assertEquals(
            "Resetting will erase every wallet, key, and cache stored on this device. " +
                "The only way to restore access afterwards is your 12- or 24-word recovery phrase.",
            string("en", R.string.forgot_pin_body),
        )
    }
}
