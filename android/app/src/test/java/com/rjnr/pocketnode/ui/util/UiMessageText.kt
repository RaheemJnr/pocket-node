package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.core.format.AmountLocale
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Resolves a [UiMessage] to its English text in a plain JVM test, from the
 * real `res/values/strings.xml`, so a test can assert the exact copy a user
 * reads without a Robolectric resource table.
 *
 * Resource ids are mapped back to names by reflection over the generated
 * `R.string`, then the text is read from the XML with the same unescaping
 * Android applies (`\'`, `\"`, `\n`) and formatted with the message's args.
 */
object UiMessageText {

    private val texts: Map<String, String> by lazy {
        val file = listOf("src/main/res/values/strings.xml", "app/src/main/res/values/strings.xml")
            .map { File(it) }
            .first { it.exists() }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            node.attributes.getNamedItem("name").nodeValue to unescape(node.textContent)
        }
    }

    private val namesById: Map<Int, String> by lazy {
        Class.forName("com.rjnr.pocketnode.R\$string").fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .associate { it.getInt(null) to it.name }
    }

    private val plurals: Map<String, Map<String, String>> by lazy {
        val file = listOf("src/main/res/values/strings.xml", "app/src/main/res/values/strings.xml")
            .map { File(it) }
            .first { it.exists() }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("plurals")
        (0 until nodes.length).associate { i ->
            val node = nodes.item(i)
            val items = node.childNodes
            node.attributes.getNamedItem("name").nodeValue to (0 until items.length)
                .map { items.item(it) }
                .filter { it.nodeName == "item" }
                .associate { it.attributes.getNamedItem("quantity").nodeValue to unescape(it.textContent) }
        }
    }

    private val pluralNamesById: Map<Int, String> by lazy {
        Class.forName("com.rjnr.pocketnode.R\$plurals").fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .associate { it.getInt(null) to it.name }
    }

    /**
     * The English text of [message], with any [CkbAmountArg] formatted in [amountLocale]
     * (en-US unless a test asks for another), as the app's resolvers do.
     */
    fun resolve(message: UiMessage, amountLocale: AmountLocale = EN_US): String = when (message) {
        is UiMessage.Plural -> {
            val forms = plurals.getValue(pluralNamesById.getValue(message.id))
            val text = if (message.quantity == 1) forms.getValue("one") else forms.getValue("other")
            String.format(text, *message.args.formatArgs(amountLocale) { resolve(it, amountLocale) })
        }
        is UiMessage.Raw -> message.text
        is UiMessage.Resource -> {
            val name = namesById.getValue(message.id)
            val text = texts.getValue(name)
            if (message.args.isEmpty()) text else String.format(text, *message.args.formatArgs(amountLocale) { resolve(it, amountLocale) })
        }
    }

    private val EN_US = requireNotNull(AmountLocale.of(".", ",", "0"))

    private fun unescape(raw: String): String =
        raw.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n")
}
