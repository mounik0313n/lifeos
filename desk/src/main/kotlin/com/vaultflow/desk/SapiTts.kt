package com.vaultflow.desk

import com.sun.jna.Platform
import com.sun.jna.WString
import com.sun.jna.platform.win32.COM.COMLateBindingObject
import com.sun.jna.platform.win32.COM.COMUtils
import com.sun.jna.platform.win32.COM.Dispatch
import com.sun.jna.platform.win32.COM.IDispatch
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.OaIdl
import com.sun.jna.platform.win32.OleAuto
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.Variant
import com.sun.jna.platform.win32.WinDef
import com.vaultflow.shared.voice.TextToSpeech
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Late-bound IDispatch wrapper with our OWN `Invoke` call (args reversed per COM rules, named
 * `DISPID_PROPERTYPUT` for property puts, and `PUT|PUTREF` for object properties such as SAPI's
 * `AudioOutputStream`, which JNA's helpers do not support).
 */
private class ComObject(val dispatch: IDispatch) {
    fun call(name: String, vararg args: Variant.VARIANT): Variant.VARIANT =
        invoke(OleAuto.DISPATCH_METHOD, name, args.toList(), wantResult = true)

    fun get(name: String, vararg args: Variant.VARIANT): Variant.VARIANT =
        invoke(OleAuto.DISPATCH_PROPERTYGET, name, args.toList(), wantResult = true)

    fun put(name: String, value: Variant.VARIANT) {
        invoke(OleAuto.DISPATCH_PROPERTYPUT, name, listOf(value), wantResult = false)
    }

    fun putRef(name: String, value: ComObject) {
        val d = value.dispatch as? Dispatch ?: error("unexpected IDispatch implementation")
        invoke(OleAuto.DISPATCH_PROPERTYPUT or OleAuto.DISPATCH_PROPERTYPUTREF, name, listOf(Variant.VARIANT(d)), wantResult = false)
    }

    fun getObject(name: String): ComObject = ComObject(asDispatch(get(name)))

    private fun invoke(flags: Int, name: String, args: List<Variant.VARIANT>, wantResult: Boolean): Variant.VARIANT {
        val id = OaIdl.DISPIDByReference()
        COMUtils.checkRC(dispatch.GetIDsOfNames(Guid.REFIID(Guid.IID_NULL), arrayOf(WString(name)), 1, LCID, id))
        val dp = OleAuto.DISPPARAMS.ByReference()
        if (args.isNotEmpty()) dp.setArgs(args.reversed().toTypedArray())
        if (flags and (OleAuto.DISPATCH_PROPERTYPUT or OleAuto.DISPATCH_PROPERTYPUTREF) != 0) {
            dp.setRgdispidNamedArgs(arrayOf(OaIdl.DISPID_PROPERTYPUT))
        }
        val result = Variant.VARIANT.ByReference()
        dp.write()
        COMUtils.checkRC(
            dispatch.Invoke(id.value, Guid.REFIID(Guid.IID_NULL), LCID, WinDef.WORD(flags.toLong()), dp, if (wantResult) result else null, null, null),
        )
        return result
    }

    companion object {
        private val LCID = WinDef.LCID(0x0409) // en-US: SAPI dispatch names are locale independent

        fun create(progId: String): ComObject = ComObject(Creator(progId).getIDispatch())

        fun asDispatch(v: Variant.VARIANT): IDispatch = when (val x = v.value) {
            is IDispatch -> x
            is com.sun.jna.Pointer -> Dispatch(x)
            else -> error("not an IDispatch: ${x?.javaClass?.simpleName}")
        }
    }

    /** JNA's CoCreateInstance-by-ProgID, used only to obtain the IDispatch. */
    private class Creator(progId: String) : COMLateBindingObject(progId, false)
}

/**
 * Default Desk TTS: the built-in Windows SAPI 5 voice (`SAPI.SpVoice`) through JNA COM. Zero
 * downloads, no subprocess, no network. All COM calls run on ONE dedicated MTA thread. Text is
 * spoken with `SVSFIsNotXML`, so a reply can never carry SAPI XML markup. [stop] is lock-free:
 * the speaking loop polls `WaitUntilDone(50 ms)` and purges the queue when asked to stop.
 */
internal class SapiTts(
    private val voiceHint: () -> String = { "" },
) : TextToSpeech, AutoCloseable {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_MULTITHREADED)
            r.run()
        }, "vf-sapi").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val stopRequested = AtomicBoolean(false)
    private var voice: ComObject? = null
    private var appliedHint: String? = null

    val isSupported: Boolean get() = Platform.isWindows()

    /** Voice descriptions installed on this machine (e.g. "Microsoft Zira Desktop - English (United States)"). */
    suspend fun voices(): List<String> = withContext(dispatcher) {
        if (!isSupported) return@withContext emptyList()
        val tokens = ComObject(ComObject.asDispatch(ensureVoice().call("GetVoices")))
        val count = tokens.get("Count").intValue()
        (0 until count).map { i ->
            ComObject(ComObject.asDispatch(tokens.call("Item", Variant.VARIANT(i)))).call("GetDescription").value?.toString().orEmpty()
        }
    }

    override suspend fun speak(text: String, rate: Int) {
        if (!isSupported || text.isBlank()) return
        stopRequested.set(false)
        withContext(dispatcher) {
            val v = ensureVoice()
            v.put("Rate", Variant.VARIANT(rate.coerceIn(-10, 10)))
            v.call("Speak", Variant.VARIANT(text), Variant.VARIANT(SVSF_ASYNC or SVSF_PURGE or SVSF_NOT_XML))
            while (!v.call("WaitUntilDone", Variant.VARIANT(POLL_MS)).booleanValue()) {
                if (stopRequested.get() || !currentCoroutineContext().isActive) {
                    v.call("Speak", Variant.VARIANT(""), Variant.VARIANT(SVSF_ASYNC or SVSF_PURGE))
                    break
                }
            }
        }
    }

    override fun stop() {
        stopRequested.set(true)
    }

    /**
     * Selftest helper: synthesizes [text] into a 16 kHz / 16-bit / mono WAV via `SAPI.SpFileStream`
     * (format `SAFT16kHz16BitMono` = 18). Uses a separate SpVoice so live speech is unaffected.
     */
    suspend fun synthesizeToWav(text: String, out: File, rate: Int = 0): Unit = withContext(dispatcher) {
        check(isSupported) { "SAPI needs Windows" }
        val v = ComObject.create("SAPI.SpVoice")
        applyHint(v, voiceHint())
        val stream = ComObject.create("SAPI.SpFileStream")
        val fmt = stream.getObject("Format")
        fmt.put("Type", Variant.VARIANT(SAFT_16K_16BIT_MONO))
        stream.putRef("Format", fmt)
        stream.call("Open", Variant.VARIANT(out.absolutePath), Variant.VARIANT(SSFM_CREATE_FOR_WRITE), Variant.VARIANT(false))
        try {
            v.putRef("AudioOutputStream", stream)
            v.put("Rate", Variant.VARIANT(rate.coerceIn(-10, 10)))
            v.call("Speak", Variant.VARIANT(text), Variant.VARIANT(SVSF_NOT_XML)) // synchronous
        } finally {
            stream.call("Close")
        }
    }

    private fun ensureVoice(): ComObject {
        val v = voice ?: ComObject.create("SAPI.SpVoice").also { voice = it }
        val hint = voiceHint()
        if (hint != appliedHint) {
            applyHint(v, hint)
            appliedHint = hint
        }
        return v
    }

    /** Selects the first installed voice whose description contains [hint] (blank = system default). */
    private fun applyHint(v: ComObject, hint: String) {
        if (hint.isBlank()) return
        val tokens = ComObject(ComObject.asDispatch(v.call("GetVoices")))
        val count = tokens.get("Count").intValue()
        for (i in 0 until count) {
            val token = ComObject(ComObject.asDispatch(tokens.call("Item", Variant.VARIANT(i))))
            val desc = token.call("GetDescription").value?.toString().orEmpty()
            if (desc.contains(hint, ignoreCase = true)) {
                v.putRef("Voice", token)
                return
            }
        }
    }

    override fun close() {
        stop()
        executor.shutdownNow()
        dispatcher.close()
    }

    companion object {
        private const val SVSF_ASYNC = 1
        private const val SVSF_PURGE = 2
        private const val SVSF_NOT_XML = 16
        private const val POLL_MS = 50
        private const val SAFT_16K_16BIT_MONO = 18
        private const val SSFM_CREATE_FOR_WRITE = 3
    }
}
