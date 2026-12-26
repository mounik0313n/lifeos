package com.vaultflow.shared.skills

/**
 * The small synonym table behind the dynamic skill map (skill-map-dynamic, 2026-12-26). Each entry maps words or
 * two-word phrases (lower-case) seen in the owner's own tasks, goals, practice logs and laptop work to one skill.
 * The owner extends it per skill: a tracked skill's keywords (Skills screen → a skill → "Words") are matched too.
 *
 * Rules: aliases are whole tokens or bigrams (never substrings, so "go" never matches "google"); very short or
 * ambiguous words are left out on purpose ("ui", "ci", "rs" = rupees). [blockers] stop an alias when the same
 * text also has one of these words ("compose" in a mail window is not Jetpack Compose).
 */
data class CatalogSkill(
    val name: String,
    val area: String,
    val aliases: Set<String>,
    val blockers: Map<String, Set<String>> = emptyMap(),
)

object SkillCatalog {
    private val MAIL = setOf("gmail", "mail", "email", "outlook", "inbox", "message", "reply")

    val ENTRIES: List<CatalogSkill> = listOf(
        CatalogSkill("Kotlin", "tech", setOf("kotlin", "kt", "coroutines", "coroutine", "ktor", "kotlinx")),
        CatalogSkill("Kotlin Multiplatform", "tech", setOf("kmp", "multiplatform", "kotlin multiplatform", "commonmain")),
        CatalogSkill("Jetpack Compose", "tech", setOf("compose", "composable", "jetpack compose", "recomposition", "compose multiplatform"), mapOf("compose" to MAIL + setOf("docker", "podman"))),
        CatalogSkill("Android", "tech", setOf("android", "apk", "android studio", "studio64", "adb", "logcat", "androidmanifest")),
        CatalogSkill("Gradle & build", "tech", setOf("gradle", "gradlew", "kts")),
        CatalogSkill("SQL & databases", "tech", setOf("sql", "sqlite", "sqldelight", "postgres", "postgresql", "mysql", "sqlcipher", "sq", "database")),
        CatalogSkill("Python", "tech", setOf("python", "py", "pandas", "numpy", "jupyter", "pycharm", "pycharm64", "django", "flask", "pytest")),
        CatalogSkill("JavaScript & TypeScript", "tech", setOf("javascript", "js", "typescript", "ts", "nodejs", "npm")),
        CatalogSkill("React", "tech", setOf("react", "jsx", "tsx", "nextjs")),
        CatalogSkill("Java", "tech", setOf("java", "jvm", "maven", "spring")),
        CatalogSkill("Rust", "tech", setOf("rust", "cargo", "rustc")),
        CatalogSkill("Go", "tech", setOf("golang")),
        CatalogSkill("C++", "tech", setOf("c++", "cpp", "cmake")),
        CatalogSkill("Swift & iOS", "tech", setOf("swift", "swiftui", "xcode", "ios")),
        CatalogSkill("Testing", "tech", setOf("test", "tests", "testing", "junit", "unittest", "tdd", "kotest", "unit test")),
        CatalogSkill("Git", "tech", setOf("git", "github", "rebase", "pull request", "gitlab")),
        CatalogSkill("System design", "tech", setOf("system design", "architecture", "design doc", "scalability", "microservices")),
        CatalogSkill("Data structures & algorithms", "tech", setOf("leetcode", "dsa", "algorithm", "algorithms", "data structures", "neetcode", "codeforces")),
        CatalogSkill("LLMs & inference", "tech", setOf("llm", "llms", "llama", "gemma", "qwen", "gguf", "inference", "prompt", "prompts", "litert")),
        CatalogSkill("Machine learning", "tech", setOf("machine learning", "pytorch", "tensorflow", "sklearn", "ml", "embeddings")),
        CatalogSkill("Docker & DevOps", "tech", setOf("docker", "dockerfile", "kubernetes", "k8s", "terraform", "github actions")),
        CatalogSkill("Linux & shell", "tech", setOf("linux", "bash", "shell", "powershell", "ps1", "wsl", "terminal")),
        CatalogSkill("Security", "tech", setOf("security", "encryption", "cryptography", "threat model", "tls")),
        CatalogSkill("UI design", "creative", setOf("figma", "ux", "ui design", "wireframe", "wireframes", "prototype")),
        CatalogSkill("Data analysis", "tech", setOf("excel", "spreadsheet", "data analysis", "tableau", "powerbi")),
        CatalogSkill("Writing", "creative", setOf("writing", "blog", "essay", "article", "newsletter")),
        CatalogSkill("Public speaking", "creative", setOf("public speaking", "presentation", "speech")),
        CatalogSkill("Interview prep", "career", setOf("interview", "interviews", "mock interview")),
        CatalogSkill("Guitar", "creative", setOf("guitar")),
        CatalogSkill("Piano", "creative", setOf("piano")),
        CatalogSkill("Drawing", "creative", setOf("drawing", "sketch", "sketching")),
        CatalogSkill("Cooking", "life", setOf("cooking", "recipe", "recipes")),
        CatalogSkill("Chess", "life", setOf("chess")),
        CatalogSkill("Photography", "creative", setOf("photography", "lightroom")),
    )

    /** Words that never count on their own (they carry no skill and appear everywhere). */
    val STOPWORDS: Set<String> = setOf(
        "the", "and", "for", "with", "from", "into", "this", "that", "to", "of", "in", "on", "at", "by", "an", "or",
        "my", "do", "fix", "add", "new", "old", "app", "file", "edit", "view", "page", "tab", "window", "untitled",
        "practice", "practise", "learn", "study", "studied", "read", "watch", "min", "mins", "minutes", "hour", "hours",
        "day", "daily", "week", "skill", "skills", "a", "is", "it", "be", "up",
    )

    /** Template targets the owner may start from (optional suggestions; the main target is dynamic). */
    val TEMPLATES get() = SkillEngine.PRESETS
}
