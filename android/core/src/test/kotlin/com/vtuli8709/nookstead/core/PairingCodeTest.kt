package com.vtuli8709.nookstead.core.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeTest {
    @Test
    fun acceptsExactlySixDigits() {
        assertTrue(PairingCode.isWellFormed("123456"))
        assertTrue(PairingCode.isWellFormed("000000"))
    }

    @Test
    fun rejectsOtherShapes() {
        assertFalse(PairingCode.isWellFormed("12345"))
        assertFalse(PairingCode.isWellFormed("1234567"))
        assertFalse(PairingCode.isWellFormed("12a456"))
        assertFalse(PairingCode.isWellFormed(" 123456"))
        assertFalse(PairingCode.isWellFormed(null))
    }

    @Test
    fun matchesOnlyTheExactCode() {
        assertTrue(PairingCode.matches("042819", "042819"))
        assertFalse(PairingCode.matches("042818", "042819"))
        assertFalse(PairingCode.matches("0428190", "042819"))
        assertFalse(PairingCode.matches("", "042819"))
        assertFalse(PairingCode.matches(null, "042819"))
        assertFalse(PairingCode.matches("042819", null))
        assertFalse(PairingCode.matches("042819", "abc123"))
    }
}
