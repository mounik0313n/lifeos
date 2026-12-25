package fixture

class Unbound {
    fun listen() {
        val a = java.net.ServerSocket(8080)
        val b = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("0.0.0.0"))
        val c = java.net.InetSocketAddress(9000)
        val d = java.net.DatagramSocket(5353)
    }
}