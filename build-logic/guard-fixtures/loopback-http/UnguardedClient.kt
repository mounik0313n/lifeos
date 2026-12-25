package fixture

import java.net.http.HttpClient

class UnguardedClient(base: String) {
    private val client: HttpClient = HttpClient.newBuilder().build()
}