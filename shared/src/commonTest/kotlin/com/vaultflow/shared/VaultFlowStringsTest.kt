package com.vaultflow.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VaultFlowStringsTest {
    @Test
    fun nowStringsAreNonBlank() {
        assertEquals("Now", VaultFlowStrings.NOW_TITLE)
        assertTrue(VaultFlowStrings.NOW_PLACEHOLDER.isNotBlank())
    }
}
