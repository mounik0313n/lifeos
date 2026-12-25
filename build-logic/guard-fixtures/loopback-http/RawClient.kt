package fixture

class RawClient {
    val client = java.net.http.HttpClient
        .newBuilder().build()

    fun fetch() {
        // remote URL constructed directly
        val u = java.net.URL("https://example.com/upload")
    }
}