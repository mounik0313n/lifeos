package fixture

class Leaky(val log: (String) -> Unit) {
    fun run(title: String, prompt: String, response: Resp, item: Item, ep: Ep) {
        android.util.Log.d("vf", "saved title=$title")
        println(prompt)
        log("llm said ${response.body}")
        println("ep ${ep.summary.take(140)}")
        System.out.println("capture ${item.rawText} done")
    }
}
