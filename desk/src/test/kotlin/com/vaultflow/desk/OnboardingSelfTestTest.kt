package com.vaultflow.desk

import com.vaultflow.shared.store.DesktopDbFactory
import com.vaultflow.shared.store.VaultFlowDatabase
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** Runs the `onboarding` selftest phase (114) on a real SQLCipher file DB in a temp profile. */
class OnboardingSelfTestTest {
    @Test
    fun onboardingPhasePassesOnARealFileDb() {
        val dir = Files.createTempDirectory("vf-onboarding-selftest").toFile()
        try {
            val driver = DesktopDbFactory(baseDir = dir).createDriver("vaultflow.db")
            try {
                val code = runBlocking { onboardingSelfTest(VaultFlowDatabase(driver), "n_onb_selftest", emptyArray()) }
                assertEquals(0, code)
            } finally {
                driver.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
