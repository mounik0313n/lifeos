package fixture

import java.net.http.HttpClient

class GuardedClient(baseUrl: String) {
    private val base = requireLoopback(baseUrl)
    private val client: HttpClient = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()
    val health = "http://127.0.0.1:8080/health"
}