package com.vaultflow.link

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallerVerifierTest {
    private class FakeFacts(
        val uids: Map<Int, List<String>> = mapOf(CORE_UID to listOf("com.vaultflow.core")),
        val certs: Map<String, Set<String>?> = mapOf(
            "com.vaultflow.link" to setOf("aa11"),
            "com.vaultflow.core" to setOf("aa11"),
        ),
        val uidSigMatch: Set<Int> = setOf(CORE_UID),
        val throwOn: Int? = null,
    ) : PackageFacts {
        override fun ownPackage() = "com.vaultflow.link"
        override fun packagesForUid(uid: Int): List<String> {
            if (uid == throwOn) throw SecurityException("boom")
            return uids[uid].orEmpty()
        }
        override fun signingCertDigests(pkg: String) = certs[pkg]
        override fun uidMatchesOwnSignature(uid: Int) = uid in uidSigMatch
    }

    @Test
    fun coreWithSameCertIsAllowed() {
        assertTrue(CallerVerifier(FakeFacts()).isAllowed(CORE_UID))
    }

    @Test
    fun unknownUidIsDenied() {
        assertFalse(CallerVerifier(FakeFacts()).isAllowed(4242))
    }

    @Test
    fun otherPackageEvenWithSameCertIsDenied() {
        val f = FakeFacts(
            uids = mapOf(OTHER_UID to listOf("com.evil.app")),
            certs = mapOf("com.vaultflow.link" to setOf("aa11"), "com.evil.app" to setOf("aa11")),
            uidSigMatch = setOf(OTHER_UID),
        )
        assertFalse(CallerVerifier(f).isAllowed(OTHER_UID))
    }

    @Test
    fun corePackageNameWithDifferentCertIsDenied() {
        val f = FakeFacts(certs = mapOf("com.vaultflow.link" to setOf("aa11"), "com.vaultflow.core" to setOf("bb22")))
        assertFalse(CallerVerifier(f).isAllowed(CORE_UID))
    }

    @Test
    fun checkSignaturesMismatchIsDenied() {
        assertFalse(CallerVerifier(FakeFacts(uidSigMatch = emptySet())).isAllowed(CORE_UID))
    }

    @Test
    fun sharedUidWithSeveralPackagesIsDenied() {
        val f = FakeFacts(uids = mapOf(CORE_UID to listOf("com.vaultflow.core", "com.vaultflow.other")))
        assertFalse(CallerVerifier(f).isAllowed(CORE_UID))
    }

    @Test
    fun missingOrEmptyCertsAreDenied() {
        assertFalse(CallerVerifier(FakeFacts(certs = mapOf("com.vaultflow.link" to setOf("aa11"), "com.vaultflow.core" to null))).isAllowed(CORE_UID))
        assertFalse(CallerVerifier(FakeFacts(certs = mapOf("com.vaultflow.link" to emptySet(), "com.vaultflow.core" to emptySet()))).isAllowed(CORE_UID))
    }

    @Test
    fun packageManagerFailureFailsClosed() {
        assertFalse(CallerVerifier(FakeFacts(throwOn = CORE_UID)).isAllowed(CORE_UID))
    }

    private companion object {
        const val CORE_UID = 10_123
        const val OTHER_UID = 10_999
    }
}
