package com.actionanand.ar.dropboxsync

/** Additional requirements for creating or rotating a password. Lengths count Unicode code points. */
data class PasswordPolicy(
    val minimumLength: Int? = null,
    val maximumLength: Int? = null,
    val requireUppercase: Boolean = false,
    val requireLowercase: Boolean = false,
    val requireNumber: Boolean = false,
    val requireSpecialCharacter: Boolean = false,
    val rejectWeakPasswords: Boolean = false,
) {
    init {
        require(minimumLength == null || minimumLength in 1..MAX_PASSWORD_BYTES)
        require(maximumLength == null || maximumLength > 0)
        require(minimumLength == null || maximumLength == null || minimumLength <= maximumLength)
        val classes = listOf(requireUppercase, requireLowercase, requireNumber, requireSpecialCharacter).count { it }
        require(maximumLength == null || maximumLength >= classes)
        require(!rejectWeakPasswords || maximumLength == null || maximumLength > 1)
    }

    /** The legacy minimum retains its original UTF-16 unit semantics. Both minimums apply. */
    fun checkCompatibility(legacyMinimumLength: Int?) {
        require(legacyMinimumLength == null || legacyMinimumLength in 1..MAX_PASSWORD_BYTES)
        require(legacyMinimumLength == null || maximumLength == null || legacyMinimumLength <= 2L * maximumLength)
    }

    fun configuredRules(legacyMinimumLength: Int? = null): List<PasswordRule> = buildList {
        if (minimumLength != null) add(PasswordRule.MINIMUM_LENGTH)
        if (legacyMinimumLength != null) add(PasswordRule.LEGACY_MINIMUM_LENGTH)
        if (maximumLength != null) add(PasswordRule.MAXIMUM_LENGTH)
        if (requireUppercase) add(PasswordRule.UPPERCASE)
        if (requireLowercase) add(PasswordRule.LOWERCASE)
        if (requireNumber) add(PasswordRule.NUMBER)
        if (requireSpecialCharacter) add(PasswordRule.SPECIAL_CHARACTER)
        if (rejectWeakPasswords) add(PasswordRule.WEAK_PASSWORD)
    }

    fun validate(password: CharSequence, legacyMinimumLength: Int? = null): PasswordValidation =
        validate(password, legacyMinimumLength, emptySet())

    /** Additional host terms participate only when weak-password screening is enabled. */
    fun validate(password: CharSequence, legacyMinimumLength: Int? = null, weakPasswordTerms: Set<String>): PasswordValidation {
        checkCompatibility(legacyMinimumLength)
        val failures = mutableSetOf<PasswordRule>()
        if (password.isEmpty()) failures += PasswordRule.EMPTY
        var index = 0
        var length = 0
        var bytes = 0L
        var uppercase = false
        var lowercase = false
        var number = false
        var special = false
        while (index < password.length) {
            val cp = Character.codePointAt(password, index)
            val width = Character.charCount(cp)
            index += width
            length++
            if (cp in 0xd800..0xdfff) failures += PasswordRule.INVALID_UNICODE
            bytes += when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                width == 1 -> 3
                else -> 4
            }
            uppercase = uppercase || Character.isUpperCase(cp)
            lowercase = lowercase || Character.isLowerCase(cp)
            number = number || Character.isDigit(cp)
            special = special || Character.getType(cp) in Character.DASH_PUNCTUATION.toInt()..Character.FINAL_QUOTE_PUNCTUATION.toInt()
        }
        if (bytes > MAX_PASSWORD_BYTES) failures += PasswordRule.TECHNICAL_LIMIT
        if (minimumLength != null && length < minimumLength) failures += PasswordRule.MINIMUM_LENGTH
        if (legacyMinimumLength != null && password.length < legacyMinimumLength) failures += PasswordRule.LEGACY_MINIMUM_LENGTH
        if (maximumLength != null && length > maximumLength) failures += PasswordRule.MAXIMUM_LENGTH
        if (requireUppercase && !uppercase) failures += PasswordRule.UPPERCASE
        if (requireLowercase && !lowercase) failures += PasswordRule.LOWERCASE
        if (requireNumber && !number) failures += PasswordRule.NUMBER
        if (requireSpecialCharacter && !special) failures += PasswordRule.SPECIAL_CHARACTER
        if (rejectWeakPasswords && (password.isEmpty() || (bytes <= MAX_PASSWORD_BYTES && WeakPasswords.matches(password, weakPasswordTerms))))
            failures += PasswordRule.WEAK_PASSWORD
        return PasswordValidation(length, failures.toSet())
    }

    fun validate(password: CharArray, legacyMinimumLength: Int? = null): PasswordValidation =
        validate(java.nio.CharBuffer.wrap(password), legacyMinimumLength)

    fun validate(password: CharArray, legacyMinimumLength: Int? = null, weakPasswordTerms: Set<String>): PasswordValidation =
        validate(java.nio.CharBuffer.wrap(password), legacyMinimumLength, weakPasswordTerms)

    companion object {
        /** UTF-8 payload capacity of the existing authenticated password vault. */
        const val MAX_PASSWORD_BYTES = 65_507
    }
}

enum class PasswordRule {
    EMPTY, INVALID_UNICODE, TECHNICAL_LIMIT, MINIMUM_LENGTH, LEGACY_MINIMUM_LENGTH, MAXIMUM_LENGTH,
    UPPERCASE, LOWERCASE, NUMBER, SPECIAL_CHARACTER, WEAK_PASSWORD,
}

/** Contains password-independent rule identifiers and a character count. */
data class PasswordValidation(val characterCount: Int, val failures: Set<PasswordRule>) {
    val isValid: Boolean get() = failures.isEmpty()
}
