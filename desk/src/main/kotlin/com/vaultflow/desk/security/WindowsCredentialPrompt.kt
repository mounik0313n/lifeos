package com.vaultflow.desk.security

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.vaultflow.shared.security.CredentialResult
import com.vaultflow.shared.security.DeviceCredentialPrompt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** `CREDUI_INFOW`. */
@Structure.FieldOrder("cbSize", "hwndParent", "pszMessageText", "pszCaptionText", "hbmBanner")
internal class CredUiInfo : Structure() {
    @JvmField var cbSize: Int = 0
    @JvmField var hwndParent: Pointer? = null
    @JvmField var pszMessageText: WString? = null
    @JvmField var pszCaptionText: WString? = null
    @JvmField var hbmBanner: Pointer? = null
}

@Suppress("FunctionName")
internal interface CredUiLib : Library {
    fun CredUIPromptForWindowsCredentialsW(
        pUiInfo: CredUiInfo,
        dwAuthError: Int,
        pulAuthPackage: IntByReference,
        pvInAuthBuffer: Pointer?,
        ulInAuthBufferSize: Int,
        ppvOutAuthBuffer: PointerByReference,
        pulOutAuthBufferSize: IntByReference,
        pfSave: IntByReference?,
        dwFlags: Int,
    ): Int

    fun CredUnPackAuthenticationBufferW(
        dwFlags: Int,
        pAuthBuffer: Pointer,
        cbAuthBuffer: Int,
        pszUserName: Pointer,
        pcchMaxUserName: IntByReference,
        pszDomainName: Pointer,
        pcchMaxDomainName: IntByReference,
        pszPassword: Pointer,
        pcchMaxPassword: IntByReference,
    ): Boolean
}

/** `LogonUserW` with the password passed as a native buffer (never a Java String, so it can be zeroed). */
@Suppress("FunctionName")
internal interface LogonLib : Library {
    fun LogonUserW(
        lpszUsername: WString,
        lpszDomain: WString?,
        lpszPassword: Pointer,
        dwLogonType: Int,
        dwLogonProvider: Int,
        phToken: WinNT.HANDLEByReference,
    ): Boolean
}

/**
 * Real Windows device-credential check for the Desk app lock (H1): the standard "Windows Security" dialog
 * (`CredUIPromptForWindowsCredentialsW`, current user's tiles only), `CredUnPackAuthenticationBufferW` into
 * native buffers, then `LogonUserW(LOGON32_LOGON_INTERACTIVE)` to let Windows say yes or no. The password lives
 * only in native memory that is zeroed in `finally`; it is never converted to a Java String, stored or logged.
 * A PIN / Windows Hello tile yields a credential `LogonUserW` cannot check: reported as [CredentialResult.Unsupported].
 * Not automatable (needs a human at the dialog): verified manually (docs/plans/h1-desk-keys-lock.md).
 */
internal class WindowsCredentialPrompt(
    private val parentWindow: () -> java.awt.Window? = { null },
) : DeviceCredentialPrompt {
    private val credui by lazy { Native.load("credui", CredUiLib::class.java) }
    private val advapi by lazy { Native.load("advapi32", LogonLib::class.java) }

    override suspend fun verify(reason: String): CredentialResult = withContext(Dispatchers.IO) {
        runCatching { verifyBlocking(reason) }.getOrElse { CredentialResult.Error(it::class.simpleName ?: "error") }
    }

    private fun verifyBlocking(reason: String): CredentialResult {
        val info = CredUiInfo().apply {
            hwndParent = parentWindow()?.let { runCatching { Native.getComponentPointer(it) }.getOrNull() }
            pszCaptionText = WString(com.vaultflow.shared.AppBrand.NAME)
            pszMessageText = WString("$reason: enter your Windows password.")
            cbSize = size()
        }
        val authPackage = IntByReference(0)
        val outBuf = PointerByReference()
        val outSize = IntByReference(0)
        val rc = credui.CredUIPromptForWindowsCredentialsW(
            info, 0, authPackage, null, 0, outBuf, outSize, null, CREDUIWIN_ENUMERATE_CURRENT_USER,
        )
        if (rc == ERROR_CANCELLED) return CredentialResult.Cancelled
        if (rc != 0) return CredentialResult.Error("CredUI $rc")
        val packed = outBuf.value ?: return CredentialResult.Error("empty credential")
        val packedSize = outSize.value
        val user = Memory(BUF_CHARS * 2L)
        val domain = Memory(BUF_CHARS * 2L)
        val password = Memory(BUF_CHARS * 2L)
        try {
            user.clear()
            domain.clear()
            password.clear()
            val cchUser = IntByReference(BUF_CHARS)
            val cchDomain = IntByReference(BUF_CHARS)
            val cchPassword = IntByReference(BUF_CHARS)
            val unpacked = credui.CredUnPackAuthenticationBufferW(
                CRED_PACK_PROTECTED_CREDENTIALS, packed, packedSize, user, cchUser, domain, cchDomain, password, cchPassword,
            )
            if (!unpacked) return CredentialResult.Unsupported("This sign-in option can't be checked here; choose your Windows password")
            val (name, dom) = splitUser(user.getWideString(0), domain.getWideString(0))
            if (name.isEmpty()) return CredentialResult.Unsupported("No user name; choose your Windows password")
            val token = WinNT.HANDLEByReference()
            val ok = advapi.LogonUserW(WString(name), dom?.let(::WString), password, LOGON32_LOGON_INTERACTIVE, LOGON32_PROVIDER_DEFAULT, token)
            token.value?.let { Kernel32.INSTANCE.CloseHandle(it) }
            return if (ok) CredentialResult.Verified else CredentialResult.Rejected
        } finally {
            password.clear()
            user.clear()
            domain.clear()
            if (packedSize > 0) packed.setMemory(0, packedSize.toLong(), 0)
            Ole32.INSTANCE.CoTaskMemFree(packed)
        }
    }

    companion object {
        private const val CREDUIWIN_ENUMERATE_CURRENT_USER = 0x200
        private const val CRED_PACK_PROTECTED_CREDENTIALS = 0x1
        private const val ERROR_CANCELLED = 1223
        private const val LOGON32_LOGON_INTERACTIVE = 2
        private const val LOGON32_PROVIDER_DEFAULT = 0
        private const val BUF_CHARS = 1024

        /** `DOMAIN\user` / `MicrosoftAccount\x@y` → (user, domain); UPN `x@y` → (x@y, null); `user` → (user, "."). */
        fun splitUser(user: String, domain: String): Pair<String, String?> {
            val slash = user.indexOf('\\')
            return when {
                slash >= 0 -> user.substring(slash + 1) to user.substring(0, slash)
                domain.isNotEmpty() -> user to domain
                '@' in user -> user to null
                else -> user to "."
            }
        }
    }
}
