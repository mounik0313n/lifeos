package fixture

class AllowlistedShell {
    fun run() {
        ProcessBuilder("cmd", "/c", "dir").start()
        ProcessBuilder(listOf("powershell.exe", "-NoProfile", "-File", "x.ps1")).start()
    }
}