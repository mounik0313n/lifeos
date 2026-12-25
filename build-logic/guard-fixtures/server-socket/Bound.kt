package fixture

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

class Bound(bindAddress: InetAddress = InetAddress.getLoopbackAddress(), port: Int = 0) {
    private val server = ServerSocket(port, 8, bindAddress)
    val peer = InetSocketAddress("192.168.1.20", 7654)
}