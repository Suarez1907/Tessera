package com.suarez.coder.skills

enum class SkillCategory(val label: String) {
    ANDROID_COMPOSE("Android / Compose"),
    KOTLIN_GRADLE("Kotlin / Gradle"),
    CI_DEVOPS("CI / DevOps"),
    GODOT_3D("Godot / 3D"),
    ARCHITECTURE_TESTING("Mimari & Test"),
    GENERAL("Genel"),
}

/**
 * Classifies skills into 6 engineering categories using path, triggers, title, description and body signals.
 */
object SkillCategorizer {

    private val SIGNALS: Map<SkillCategory, List<String>> = mapOf(
        SkillCategory.ANDROID_COMPOSE to listOf(
            "compose", "jetpack", "android", "material3", "material 3", "viewmodel", "insets",
            "lazycolumn", "roborazzi", "apk", "emulator", "activity", "recomposition",
        ),
        SkillCategory.KOTLIN_GRADLE to listOf(
            "kotlin", "gradle", "gradlew", "build.gradle", "coroutines", "ksp", "kapt",
            "build scan", "jvm", "dependency", "maven",
        ),
        SkillCategory.CI_DEVOPS to listOf(
            "github actions", "workflow", "ci/cd", "ci ", "release", "deploy", "docker",
            "pipeline", "artifact", "runner", "yaml", "devops", "git ",
        ),
        SkillCategory.GODOT_3D to listOf(
            "godot", "gdscript", "blender", "bpy", "3d", "3b", "glb", "mesh", "shader",
            "manim", "remotion", "video", "animation", "render",
        ),
        SkillCategory.ARCHITECTURE_TESTING to listOf(
            "architecture", "mimari", "test", "junit", "tdd", "debug", "debugging",
            "review", "code-review", "refactor", "plan", "verify", "mutation", "invariant",
        ),
    )

    fun categorize(skill: Skill): SkillCategory {
        val header = listOfNotNull(skill.name, skill.path, skill.workflow, skill.description)
            .joinToString(" ")
            .plus(" ")
            .plus(skill.triggers.joinToString(" "))
            .lowercase()
        val body = skill.body.take(1200).lowercase()

        var best = SkillCategory.GENERAL
        var bestScore = 0
        for ((category, keywords) in SIGNALS) {
            var score = 0
            for (kw in keywords) {
                if (header.contains(kw)) score += 3
                if (body.contains(kw)) score += 1
            }
            if (score > bestScore) {
                bestScore = score
                best = category
            }
        }
        return best
    }

    /** Infers relevant skill categories from the active repository's stack signals. */
    fun inferRepoCategories(
        repoName: String = "",
        files: List<String> = emptyList(),
        dependencies: List<String> = emptyList(),
    ): Set<SkillCategory> {
        val hay = (listOf(repoName) + files + dependencies).joinToString(" ").lowercase()
        val out = LinkedHashSet<SkillCategory>()
        if (hay.contains("compose") || hay.contains("android") || hay.contains("androidx")) {
            out += SkillCategory.ANDROID_COMPOSE
        }
        if (hay.contains(".kt") || hay.contains("gradle") || hay.contains("kotlin")) {
            out += SkillCategory.KOTLIN_GRADLE
        }
        if (hay.contains(".github/workflows") || hay.contains("workflow") || hay.contains("dockerfile")) {
            out += SkillCategory.CI_DEVOPS
        }
        if (hay.contains("godot") || hay.contains(".gd") || hay.contains("blender") || hay.contains(".blend") || hay.contains("remotion")) {
            out += SkillCategory.GODOT_3D
        }
        if (hay.contains("test") || hay.contains("junit") || hay.contains("robolectric") || hay.contains("roborazzi")) {
            out += SkillCategory.ARCHITECTURE_TESTING
        }
        return out
    }

    /** Short one-line "Ne işe yarar?" summary for UI cards. */
    fun shortSummary(skill: Skill): String {
        val first = skill.description.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        return if (first.length <= 100) first else first.take(99).trimEnd() + "…"
    }
}
