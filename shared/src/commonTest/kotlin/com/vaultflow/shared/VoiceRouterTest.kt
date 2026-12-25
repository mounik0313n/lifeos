package com.vaultflow.shared

import com.vaultflow.shared.voice.VoiceRoute
import com.vaultflow.shared.voice.VoiceRoute.ASK
import com.vaultflow.shared.voice.VoiceRoute.CAPTURE
import com.vaultflow.shared.voice.VoiceRouter
import com.vaultflow.shared.voice.VoiceText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Slice 10: deterministic voice routing golden set (synthetic utterances, English + Hinglish + Devanagari). */
class VoiceRouterTest {
    private val golden: List<Pair<String, VoiceRoute>> = listOf(
        // Plain captures (dictation).
        "buy milk and bread" to CAPTURE,
        "call the plumber tomorrow at 10am" to CAPTURE,
        "pay the electricity bill on friday" to CAPTURE,
        "Renew the passport next week." to CAPTURE,
        "book a table for saturday dinner" to CAPTURE,
        "send the report to the team by 5 p.m." to CAPTURE,
        "gym at 7 am" to CAPTURE,
        "water the plants" to CAPTURE,
        // Explicit capture prefixes win even over question shape.
        "note: idea for a weekend trek to the hills" to CAPTURE,
        "note why the build broke" to CAPTURE,
        "idea: a reading corner in the study" to CAPTURE,
        "remind me tomorrow at 5 pm to call the plumber" to CAPTURE,
        "Remind me to ask the doctor why my knee hurts?" to CAPTURE,
        "reminder: dentist on monday 9am" to CAPTURE,
        "remember to carry the umbrella" to CAPTURE,
        "add buy eggs" to CAPTURE,
        "add a task to renew the insurance" to CAPTURE,
        "Add task: email the landlord" to CAPTURE,
        "todo clean the garage" to CAPTURE,
        // English requests.
        "what is on my list today" to ASK,
        "What's due this week?" to ASK,
        "when is the dentist appointment" to ASK,
        "where did I put the passport task" to ASK,
        "how much time do I have before the meeting" to ASK,
        "why is my plan so full today" to ASK,
        "which task should I do first" to ASK,
        "should I move the dentist to friday?" to ASK,
        "can you push the passport renewal to next monday" to ASK,
        "could you plan my afternoon" to ASK,
        "plan my day" to ASK,
        "tell me what I have tomorrow" to ASK,
        "show me overdue tasks" to ASK,
        "ask move the gym to the evening" to ASK,
        "the meeting is at 3, right?" to ASK,
        "do I have anything after 6" to ASK,
        // Hinglish (romanized).
        "kal ka plan kya hai" to ASK,
        "kya aaj koi meeting hai" to ASK,
        "kab hai dentist ka appointment" to ASK,
        "aaj kitne tasks bache hain batao" to ASK,
        "meeting kitne baje hai kya" to ASK,
        "kal subah doodh lana" to CAPTURE,
        "shaam ko mummy ko call karna" to CAPTURE,
        "yaad dila dena kal 5 baje bill bharna" to CAPTURE,
        "mujhe yaad dilana sunday ko car wash" to CAPTURE,
        // Devanagari.
        "क्या आज कोई मीटिंग है" to ASK,
        "कल का प्लान बताओ" to ASK,
        "कल सुबह दूध लाना" to CAPTURE,
        "याद दिलाना कल पाँच बजे बिल भरना" to CAPTURE,
    )

    @Test
    fun goldenSetRoutesAsExpected() {
        assertTrue(golden.size >= 40, "golden set must have >= 40 utterances (has ${golden.size})")
        val wrong = golden.filter { (t, want) -> VoiceRouter.route(t).route != want }
            .map { (t, want) -> "$want <- '$t' (got ${VoiceRouter.route(t).route}/${VoiceRouter.route(t).reason})" }
        assertTrue(wrong.isEmpty(), "misrouted:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun prefixesAreStrippedOnlyWhereTheyAreRouteWords() {
        assertEquals("buy eggs", VoiceRouter.route("add buy eggs").text)
        assertEquals("renew the insurance", VoiceRouter.route("add a task to renew the insurance").text)
        assertEquals("move the gym to the evening", VoiceRouter.route("Ask move the gym to the evening").text)
        // "remind me" / "note:" stay: CaptureHandler uses them to pick the kind.
        assertEquals("remind me tomorrow at 5pm to call the plumber", VoiceRouter.route("remind me tomorrow at 5 p.m. to call the plumber.").text)
        assertEquals("note: idea", VoiceRouter.route("note: idea").text)
        // "address" is not "add".
        assertEquals("address the envelope", VoiceRouter.route("address the envelope").text)
        assertEquals("default_capture", VoiceRouter.route("address the envelope").reason)
    }

    @Test
    fun wordBoundariesAreRespected() {
        assertEquals(CAPTURE, VoiceRouter.route("whatsapp mom about dinner").route) // "what" + letters
        assertEquals(CAPTURE, VoiceRouter.route("planned leave on friday").route) // "plan" + letters
        assertEquals(CAPTURE, VoiceRouter.route("howrah station ticket").route)
        assertEquals(ASK, VoiceRouter.route("what's next").route)
    }

    @Test
    fun emptyAndWhitespace() {
        assertEquals("", VoiceRouter.route("   ").text)
        assertEquals("empty", VoiceRouter.route("").reason)
    }

    @Test
    fun normalizeDictationArtefacts() {
        assertEquals("call at 5pm", VoiceText.normalize("  call   at 5 p.m. "))
        assertEquals("wake at 6:30am", VoiceText.normalize("wake at 6:30 a.m."))
        assertEquals("is it 5pm?", VoiceText.normalize("is it 5 P.M.?"))
        assertEquals("buy milk", VoiceText.normalize("buy milk!"))
        assertEquals("दूध लाना", VoiceText.normalize("दूध लाना।"))
    }
}
