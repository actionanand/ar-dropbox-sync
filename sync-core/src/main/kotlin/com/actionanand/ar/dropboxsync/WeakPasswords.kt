package com.actionanand.ar.dropboxsync

/** Local comparisons only. Case folding and substitutions never affect the actual password. */
internal object WeakPasswords {
    private val words by lazy {
        checkNotNull(javaClass.getResourceAsStream("/ar-dropbox-sync/common-passwords.txt"))
            .bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.filter(String::isNotEmpty).map { word -> word.map(::asciiLower).joinToString("") }
                    .distinct().sorted().toList()
            }
    }
    private val keyboardRows = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm",
        "1qaz", "2wsx", "3edc", "4rfv", "5tgb", "6yhn", "7ujm")

    fun matches(password: CharSequence): Boolean {
        val candidate = CharArray(password.length) { asciiLower(password[it]) }
        try {
            if (candidate.indices.all { candidate[it] == candidate[0] }) return true
            if (known(candidate, candidate.size)) return true
            val suffixFloor = maxOf(4, candidate.size - 6)
            var stem = candidate.size
            while (stem > suffixFloor && candidate[stem - 1].isAsciiSuffix()) stem--
            val suffixIsNumericBase = (suffixFloor until candidate.size).any { cut ->
                candidate[cut - 1] in '0'..'9' && sequence(candidate, cut) &&
                    (cut until candidate.size).all { candidate[it] in "abc!@#$%0123456789" }
            }
            if (suffixIsNumericBase || (stem != candidate.size && known(candidate, stem))) return true
            for (index in candidate.indices) candidate[index] = when (val character = candidate[index]) {
                '@', '4' -> 'a'
                '0' -> 'o'
                '1', '!' -> 'i'
                '3' -> 'e'
                '5', '$' -> 's'
                '7' -> 't'
                else -> character
            }
            return known(candidate, candidate.size) || (stem != candidate.size && known(candidate, stem))
        } finally {
            candidate.fill('\u0000')
        }
    }

    private fun known(candidate: CharArray, length: Int): Boolean = sequence(candidate, length) ||
        words.binarySearch { word ->
            val mismatch = (0 until minOf(word.length, length)).firstOrNull { word[it] != candidate[it] }
            if (mismatch != null) word[mismatch] - candidate[mismatch] else word.length - length
        } >= 0

    private fun sequence(candidate: CharArray, length: Int): Boolean {
        if (length < 4) return false
        val range = if (candidate[0] in '0'..'9') '0'..'9' else 'a'..'z'
        val step = candidate[1] - candidate[0]
        if ((step == 1 || step == -1) && (0 until length).all { index ->
                candidate[index] in range && (index == 0 || candidate[index] - candidate[index - 1] == step)
            }) return true
        return keyboardRows.any { row ->
            val first = row.indexOf(candidate[0])
            first >= 0 && listOf(1, -1).any { direction ->
                first + (length - 1) * direction in row.indices &&
                    (0 until length).all { row[first + it * direction] == candidate[it] }
            }
        }
    }

    private fun Char.isAsciiSuffix(): Boolean = this in '0'..'9' || this in '!'..'/' ||
        this in ':'..'@' || this in '['..'`' || this in '{'..'~'

    private fun asciiLower(character: Char): Char = if (character in 'A'..'Z') character.lowercaseChar() else character
}
