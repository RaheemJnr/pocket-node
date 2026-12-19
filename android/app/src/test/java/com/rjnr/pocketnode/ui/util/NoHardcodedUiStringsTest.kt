package com.rjnr.pocketnode.ui.util

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source guard: user-visible text must come from resources so it can be
 * translated.
 *
 * The scanner reads whole files (so a literal on the line after `Text(` is
 * seen), skips comments, and understands string templates and raw strings.
 * A literal containing a letter is reported when it is:
 *  - the value of a named argument such as `text =`, `title =`, `label =`,
 *    `contentDescription =`, `body =`, `description =`, `actionLabel =`;
 *  - inside the parentheses of a UI call: any capitalised composable
 *    (`Text(`, `Icon(`, `SectionHeader(` ...) when it reads like prose, or a
 *    known text sink (`showSnackbar(`, `setTitle(`, `setText(`,
 *    `setContentTitle(`, `setContentText(`, `makeText(`, `createChooser(` ...);
 *  - the argument of `UiMessage.Raw(`.
 * This also catches `Text(if (x) "A" else "B")`, elvis fallbacks and `when`
 * branches written inside such a call.
 *
 * A literal that is genuinely not user-facing is allowed by putting
 * `i18n-allow: <reason>` in a comment on the same line or the line above, or
 * by listing the whole file in [allowedFiles] with a reason.
 */
class NoHardcodedUiStringsTest {

    private val namedArguments = setOf(
        "text", "title", "label", "subtitle", "contentDescription", "placeholder", "supportingText",
        "message", "hint", "confirmText", "dismissText", "body", "description", "actionLabel",
        "headline", "summary", "helper", "buttonText", "header",
    )

    private val lowerCaseSinks = setOf(
        "showSnackbar", "setTitle", "setMessage", "setText", "setContentTitle", "setContentText",
        "setSubText", "setPositiveButton", "setNegativeButton", "setHint", "setError", "makeText",
        "createChooser", "choose", "notify", "choice", "setNegativeButtonText",
    )

    /** Capitalised callees that take strings which are not shown to the user. */
    private val nonUiCallees = setOf(
        "Query", "Deprecated", "SuppressLint", "EXISTS", "Color", "Regex", "File", "Uri", "Intent",
        "Pair", "Triple", "SimpleDateFormat", "Locale", "Json", "OutPoint", "Script", "CellDep",
        "Modifier", "Offset", "Insert", "Entity", "ColumnInfo", "Index", "ForeignKey", "TypeConverter",
    )

    /** Whole files whose literals are not user-facing, each with its reason. */
    private val allowedFiles = mapOf(
        "KeystoreV2MigrationRunner.kt" to "Outcome.Failed reasons are only logged, never shown",
        "WalletMigrationHelper.kt" to "seeds the stored default wallet name, not UI copy",
        "NodeLifecycle.kt" to "nodeStatus is a diagnostic state, not displayed",
    )

    private data class Literal(val start: Int, val text: String)

    private fun sourceRoot(): File =
        listOf("src/main/java", "app/src/main/java").map { File(it) }.first { it.exists() }

    private fun literals(s: String): List<Literal> {
        val out = mutableListOf<Literal>()
        var i = 0
        val n = s.length
        while (i < n) {
            when {
                s.startsWith("//", i) -> { val e = s.indexOf('\n', i); i = if (e < 0) n else e }
                s.startsWith("/*", i) -> { val e = s.indexOf("*/", i); i = if (e < 0) n else e + 2 }
                s.startsWith("\"\"\"", i) -> {
                    val e = s.indexOf("\"\"\"", i + 3)
                    out += Literal(i, s.substring(i + 3, if (e < 0) n else e))
                    i = if (e < 0) n else e + 3
                }
                s[i] == '\'' -> {
                    val m = Regex("""'(?:\\.[^']*|[^'\\])'""").matchAt(s, i)
                    i += m?.value?.length ?: 1
                }
                s[i] == '"' -> {
                    var j = i + 1
                    val text = StringBuilder()
                    while (j < n && s[j] != '"') {
                        if (s[j] == '\\') { text.append(s, j, minOf(j + 2, n)); j += 2; continue }
                        if (s[j] == '$' && j + 1 < n && s[j + 1] == '{') {
                            var depth = 1
                            j += 2
                            while (j < n && depth > 0) {
                                when (s[j]) {
                                    '{' -> depth++
                                    '}' -> depth--
                                    '"' -> { j++; while (j < n && s[j] != '"') j += if (s[j] == '\\') 2 else 1 }
                                }
                                j++
                            }
                            continue
                        }
                        text.append(s[j]); j++
                    }
                    out += Literal(i, text.toString())
                    i = j + 1
                }
                else -> i++
            }
        }
        return out
    }

    /** Name of the call whose parentheses enclose [pos], or null. */
    private fun enclosingCallee(s: String, pos: Int): String? {
        var depth = 0
        var i = pos - 1
        while (i >= 0) {
            when (s[i]) {
                ')' -> depth++
                '(' -> if (depth == 0) {
                    val head = s.substring(maxOf(0, i - 60), i)
                    return Regex("""([A-Za-z_][A-Za-z0-9_.]*)\s*$""").find(head)?.groupValues?.get(1)?.substringAfterLast('.')
                } else depth--
            }
            i--
        }
        return null
    }

    private fun reason(s: String, lit: Literal): String? {
        val before = s.substring(0, lit.start).trimEnd()
        Regex("""\b([A-Za-z]+)\s*=\s*$""").find(before)?.let { if (it.groupValues[1] in namedArguments) return "named argument ${it.groupValues[1]}" }
        if (Regex("""UiMessage\.Raw\(\s*$""").containsMatchIn(before)) return "UiMessage.Raw"
        val callee = enclosingCallee(s, lit.start) ?: return null
        if (callee in lowerCaseSinks) return "call $callee"
        if (callee[0].isUpperCase() && callee !in nonUiCallees && !callee.endsWith("Exception") && !callee.endsWith("Error")) {
            val proseLike = ' ' in lit.text.trim() || Regex("^[A-Z][a-z]").containsMatchIn(lit.text)
            if (callee == "Text" || proseLike) return "call $callee"
        }
        return null
    }

    @Test
    fun `no hardcoded user visible string literals in app sources`() {
        val offenders = mutableListOf<String>()
        sourceRoot().walkTopDown().filter { it.isFile && it.extension == "kt" && it.name !in allowedFiles }.forEach { file ->
            val s = file.readText()
            val lines = s.split('\n')
            literals(s).forEach { lit ->
                if (lit.text.none { it.isLetter() }) return@forEach
                val line = s.substring(0, lit.start).count { it == '\n' }
                val here = lines[line]
                if ("i18n-allow" in here || (line > 0 && "i18n-allow" in lines[line - 1])) return@forEach
                if (Regex("""\b(Log\.|logger\.|println|require\(|check\(|error\()""").containsMatchIn(here) && "Text(" !in here) return@forEach
                reason(s, lit)?.let { offenders += "${file.path}:${line + 1}: ($it) \"${lit.text.take(60)}\"" }
            }
        }
        assertTrue(
            "Hardcoded UI strings (move to res/values/strings.xml or add an i18n-allow comment):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }
}
