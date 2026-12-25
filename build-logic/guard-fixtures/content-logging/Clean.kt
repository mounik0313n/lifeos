package fixture

class Clean(val log: (String) -> Unit) {
    fun run(itemId: String, ms: Double, code: Int, reply: String?, transcript: Tr) {
        android.util.Log.i(TAG, "SUBMIT id=$itemId ms=$ms")
        log("llm request id=$itemId status=$code")
        println("PASS capture-latency reply_chars=${reply?.length ?: 0} lang=${transcript.language}")
    }
    companion object { const val TAG = "vf" }
}
