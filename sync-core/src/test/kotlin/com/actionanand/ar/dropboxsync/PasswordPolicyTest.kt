package com.actionanand.ar.dropboxsync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PasswordPolicyTest {

    @Test fun screensRepeatedPatternsAndBoundedDecorationsWithoutMatchingSubstrings() {
        val policy = PasswordPolicy(rejectWeakPasswords = true)
        val terms = setOf("LocalTell")
        for (weak in listOf("Aa1!Aa1!", "Aa1!Aa1!Aa1!", "111111Aa!", "!Aa111111", "7!Qwertyui#", "!7654321Aa", "LocalTell1!")) {
            assertTrue(PasswordRule.WEAK_PASSWORD in policy.validate(weak, null, terms).failures, weak)
        }
        for (strong in listOf("Aa1!Xa1!", "111111Xz!", "azQwertyui!", "7!7654321Zp", "LocalTellRidge9!", "InLocalTell7!")) {
            assertTrue(policy.validate(strong, null, terms).isValid, strong)
        }
        assertTrue(policy.validate("LocalTell1!").isValid)
        assertTrue(PasswordPolicy().validate("LocalTell1!", null, terms).isValid)
        assertTrue(PasswordRule.WEAK_PASSWORD in policy.validate("Ar12!", null, setOf("AR")).failures)
        assertTrue(policy.validate("ArVine12!", null, setOf("AR")).isValid)
    }
    private val host = PasswordPolicy(8, 18, requireUppercase = true, requireLowercase = true,
        requireNumber = true, requireSpecialCharacter = true, rejectWeakPasswords = true)

    @Test fun defaultsOnlyEnforceTechnicalRequirements() {
        val smartDefaults = PasswordPolicy()
        assertTrue(smartDefaults.configuredRules().isEmpty())
        assertTrue(smartDefaults.validate("x").isValid)
        assertTrue(smartDefaults.validate("password").isValid)
        assertTrue(smartDefaults.validate("  ").isValid)
        assertEquals(setOf(PasswordRule.EMPTY), smartDefaults.validate("").failures)
        assertEquals(setOf(PasswordRule.INVALID_UNICODE), smartDefaults.validate("\uD800").failures)
        assertEquals(setOf(PasswordRule.TECHNICAL_LIMIT), smartDefaults.validate("🔒".repeat(16_377)).failures)
    }

    @Test fun independentlyEvaluatesConfiguredRulesAtLocalTellBoundaries() {
        val eight = "Ta9!kX3z"
        val eighteen = eight + "R5^uPq7HNd"
        assertEquals(setOf(PasswordRule.MINIMUM_LENGTH), host.validate(eight.dropLast(1)).failures)
        assertTrue(host.validate(eight).isValid)
        assertTrue(host.validate(eighteen).isValid)
        assertEquals(setOf(PasswordRule.MAXIMUM_LENGTH), host.validate(eighteen + "Z").failures)
        assertEquals(setOf(PasswordRule.UPPERCASE), host.validate("ta9!kx3z").failures)
        assertEquals(setOf(PasswordRule.LOWERCASE), host.validate("TA9!KX3Z").failures)
        assertEquals(setOf(PasswordRule.NUMBER), host.validate("TaQ!kXPz").failures)
        assertEquals(setOf(PasswordRule.SPECIAL_CHARACTER), host.validate("Ta9BkX3z").failures)
        assertEquals(setOf(PasswordRule.NUMBER), PasswordPolicy(requireNumber = true).validate("a").failures)
    }

    @Test fun screensWholePasswordsAndPredictableVariantsLocally() {
        val policy = PasswordPolicy(rejectWeakPasswords = true)
        for (weak in listOf("12345678", "87654321", "qwertyui", "password", "password123", "Password1!",
            "12345678Aa!", "Qwerty123!", "aaaaa", "1qaz", "p@ssw0rd2026!", "thunder")) {
            assertTrue(PasswordRule.WEAK_PASSWORD in policy.validate(weak).failures, "Expected a weak fixture to fail")
        }
        assertEquals(setOf(PasswordRule.WEAK_PASSWORD), host.validate("Password1!").failures)
        assertTrue(policy.validate("Lavender-password-in-a-long-sentence!6").isValid)
    }

    @Test fun unicodeCodePointsAndLegacyUtf16MinimumStayDistinct() {
        val password = "𐐀𐐨௭🔐"
        val policy = PasswordPolicy(4, 4, requireUppercase = true, requireLowercase = true,
            requireNumber = true, requireSpecialCharacter = true)
        assertEquals(4, policy.validate(password).characterCount)
        assertTrue(policy.validate(password, legacyMinimumLength = 7).isValid)
        assertEquals(setOf(PasswordRule.LEGACY_MINIMUM_LENGTH), policy.validate(password, 8).failures)
        assertFalse(PasswordPolicy(requireSpecialCharacter = true).validate(" ").isValid)
    }

    @Test fun impossibleConfigurationFailsEarly() {
        assertFailsWith<IllegalArgumentException> { PasswordPolicy(minimumLength = 0) }
        assertFailsWith<IllegalArgumentException> { PasswordPolicy(9, 8) }
        assertFailsWith<IllegalArgumentException> { PasswordPolicy(maximumLength = 1, requireUppercase = true, requireNumber = true) }
        assertFailsWith<IllegalArgumentException> { PasswordPolicy(maximumLength = 4).checkCompatibility(9) }
    }
}
