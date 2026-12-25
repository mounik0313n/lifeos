package com.vaultflow.link

import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.Process
import com.vaultflow.shared.sync.PipeBinderContract
import java.security.MessageDigest

/** What the caller check needs from PackageManager (injectable so the decision logic is host-tested). */
interface PackageFacts {
    fun ownPackage(): String

    fun packagesForUid(uid: Int): List<String>

    /** SHA-256 (hex) of the package's signing certificates, or null if the package is not visible/installed. */
    fun signingCertDigests(pkg: String): Set<String>?

    /** PackageManager.checkSignatures(uid, myUid) == SIGNATURE_MATCH. */
    fun uidMatchesOwnSignature(uid: Int): Boolean
}

/**
 * Decides, on EVERY PipeService call (ARCHITECTURE §19), whether the calling UID may use the pipe:
 * exactly one package for the UID (no shared UIDs), that package is CORE, and its signing certificates
 * equal LINK's own (belt and braces on top of the `signature` permission guarding the service).
 */
class CallerVerifier(
    private val facts: PackageFacts,
    private val allowedPackages: Set<String> = setOf(PipeBinderContract.CORE_PACKAGE),
) {
    fun isAllowed(uid: Int): Boolean = runCatching {
        val pkgs = facts.packagesForUid(uid)
        if (pkgs.size != 1) return@runCatching false
        val pkg = pkgs.single()
        if (pkg !in allowedPackages) return@runCatching false
        if (!facts.uidMatchesOwnSignature(uid)) return@runCatching false
        val mine = facts.signingCertDigests(facts.ownPackage())
        val theirs = facts.signingCertDigests(pkg)
        !mine.isNullOrEmpty() && mine == theirs
    }.getOrDefault(false)
}

class AndroidPackageFacts(private val pm: PackageManager, private val own: String) : PackageFacts {
    override fun ownPackage(): String = own

    override fun packagesForUid(uid: Int): List<String> = pm.getPackagesForUid(uid)?.toList().orEmpty()

    override fun uidMatchesOwnSignature(uid: Int): Boolean =
        pm.checkSignatures(uid, Process.myUid()) == PackageManager.SIGNATURE_MATCH

    override fun signingCertDigests(pkg: String): Set<String>? {
        val info = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
            } else {
                legacyPackageInfo(pkg)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        }
        val si = info.signingInfo ?: return null
        val sigs: Array<Signature> = if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory
        return sigs.map { sha256Hex(it.toByteArray()) }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun legacyPackageInfo(pkg: String) = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)

    private fun sha256Hex(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
