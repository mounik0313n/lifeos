package fixture

import java.io.File

class Impure {
    // fully-qualified uses on the lines below
    val id = java.util.UUID.randomUUID()
    fun log() = android.util.Log.d("t", "x")
    val c = javax.crypto.Cipher.getInstance("AES")
}