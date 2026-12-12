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

    fun matches(password: CharSequence, terms: Set<String>): Boolean {
        val candidate = CharArray(password.length) { asciiLower(password[it]) }
        try {
            if (repeats(candidate) || known(candidate, 0, candidate.size, terms)) return true
            val variants = buildList {
                val shortestStem = minOf(4, terms.minOfOrNull(String::length)?.coerceAtLeast(1) ?: 4)
                val maxDecoration = minOf(6, candidate.size - shortestStem)
                for (prefix in 0..maxDecoration) {
                    if (!decoration(candidate, 0, prefix)) continue
                    for (suffix in 0..(maxDecoration - prefix)) {
                        if (prefix + suffix == 0) continue
                        val end = candidate.size - suffix
                        if (decoration(candidate, end, candidate.size)) add(prefix until end)
                    }
                }
            }
            if (variants.any { stem -> knownStem(candidate, stem, terms) ||
                    (stem.last - stem.first >= 3 && stem.all { candidate[it] == candidate[stem.first] }) }) return true
            for (index in candidate.indices) candidate[index] = when (val character = candidate[index]) {
                '@', '4' -> 'a'
                '0' -> 'o'
                '1', '!' -> 'i'
                '3' -> 'e'
                '5', '$' -> 's'
                '7' -> 't'
                else -> character
            }
            return known(candidate, 0, candidate.size, terms) ||
                variants.any { knownStem(candidate, it, terms) }
        } finally {
            candidate.fill('\u0000')
        }
    }

    private fun repeats(candidate: CharArray): Boolean {
        if (candidate.size < 2 || candidate.all { it == candidate[0] }) return true
        val prefixes = IntArray(candidate.size)
        for (index in 1 until candidate.size) {
            var length = prefixes[index - 1]
            while (length > 0 && candidate[index] != candidate[length]) length = prefixes[length - 1]
            if (candidate[index] == candidate[length]) length++
            prefixes[index] = length
        }
        val period = candidate.size - prefixes.last()
        return period < candidate.size && candidate.size % period == 0
    }

    private fun knownStem(candidate: CharArray, stem: IntRange, terms: Set<String>): Boolean =
        if (stem.last - stem.first >= 3) known(candidate, stem.first, stem.last + 1, terms)
        else matchesTerm(candidate, stem.first, stem.last + 1, terms)

    private fun matchesTerm(candidate: CharArray, start: Int, end: Int, terms: Set<String>): Boolean =
        terms.any { term ->
            term.length == end - start && term.indices.all { asciiLower(term[it]) == candidate[start + it] }
        }

    private fun known(candidate: CharArray, start: Int, end: Int, terms: Set<String>): Boolean =
        sequence(candidate, start, end - start) || matchesTerm(candidate, start, end, terms) ||
        words.binarySearch { word ->
            val length = end - start
            val mismatch = (0 until minOf(word.length, length)).firstOrNull { word[it] != candidate[start + it] }
            if (mismatch != null) word[mismatch] - candidate[start + mismatch] else word.length - length
        } >= 0

    private fun sequence(candidate: CharArray, start: Int, length: Int): Boolean {
        if (length < 4) return false
        if (length > 26) return false
        val range = if (candidate[start] in '0'..'9') '0'..'9' else 'a'..'z'
        val step = candidate[start + 1] - candidate[start]
        if ((step == 1 || step == -1) && (start until start + length).all { index ->
                candidate[index] in range && (index == start || candidate[index] - candidate[index - 1] == step)
            }) return true
        return keyboardRows.any { row ->
            val first = row.indexOf(candidate[start])
            first >= 0 && listOf(1, -1).any { direction ->
                first + (length - 1) * direction in row.indices &&
                    (0 until length).all { row[first + it * direction] == candidate[start + it] }
            }
        }
    }

    private fun decoration(candidate: CharArray, start: Int, end: Int): Boolean =
        (start until end).all { candidate[it] in 'a'..'c' || candidate[it].isAsciiDecoration() }

    private fun Char.isAsciiDecoration(): Boolean = this in '0'..'9' || this in '!'..'/' ||
        this in ':'..'@' || this in '['..'`' || this in '{'..'~'

    private fun asciiLower(character: Char): Char = if (character in 'A'..'Z') character.lowercaseChar() else character
}
