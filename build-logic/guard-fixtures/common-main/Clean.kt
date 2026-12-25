package fixture

import kotlinx.coroutines.flow.Flow

/** KDoc may mention java.io.File and android.content.Intent freely. */
class Clean {
    // a comment with java.util.UUID is fine
    val action = "android.intent.action.SEND"
    val raw = """java.lang.Runtime is just text here"""
    val ch = 'j'
}