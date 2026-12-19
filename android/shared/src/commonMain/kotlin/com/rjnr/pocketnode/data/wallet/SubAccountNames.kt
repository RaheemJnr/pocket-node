package com.rjnr.pocketnode.data.wallet

/**
 * The name the app stores for a sub-account nobody named: "Sub-account N".
 *
 * It is stored in English, because a stored name must not change when the
 * phone's language does, and a rename field shows exactly what is stored. A
 * screen that shows the name checks [autoIndex] and, when the stored name is
 * exactly this pattern, shows its own localized "Sub-account %d" instead. A
 * name the user typed, or one the app had to make unique ("<Parent> account
 * N", a counter in brackets), is shown as stored.
 */
object SubAccountNames {
    const val AUTO_PREFIX = "Sub-account "

    /** The auto name for account [index]. */
    fun auto(index: Int): String = "$AUTO_PREFIX$index"

    /**
     * The account number when [name] is exactly an auto name ("Sub-account 3"), else null.
     * Exact means no surrounding spaces, no leading zero, and only ASCII digits after the
     * prefix, so a typed "Sub-account 3 savings" or "sub-account 3" stays the user's own.
     */
    fun autoIndex(name: String): Int? {
        if (!name.startsWith(AUTO_PREFIX)) return null
        val digits = name.substring(AUTO_PREFIX.length)
        if (digits.isEmpty() || digits.length > 9 || digits[0] == '0') return null
        if (!digits.all { it in '0'..'9' }) return null
        return digits.toInt()
    }
}
