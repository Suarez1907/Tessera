package com.suarez.coder

import com.suarez.coder.skills.Skill
import com.suarez.coder.skills.SkillCategorizer
import com.suarez.coder.skills.SkillCategory
import com.suarez.coder.skills.SkillRanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRankerTest {

    private fun skill(
        name: String,
        desc: String,
        body: String = "",
        usage: Int = 0,
        ciOk: Int = 0,
        ciTotal: Int = 0,
    ) = Skill(
        name = name,
        description = desc,
        body = body,
        usageCount = usage,
        ciSuccesses = ciOk,
        ciAttempts = ciTotal,
    )

    @Test
    fun categorizerMatchesExpectedEngineeringCategories() {
        assertEquals(
            SkillCategory.ANDROID_COMPOSE,
            SkillCategorizer.categorize(skill("android-compose", "Jetpack Compose Material 3 UI rules")),
        )
        assertEquals(
            SkillCategory.KOTLIN_GRADLE,
            SkillCategorizer.categorize(skill("gradle-perf", "Optimize Gradle build and Kotlin KSP")),
        )
        assertEquals(
            SkillCategory.CI_DEVOPS,
            SkillCategorizer.categorize(skill("gh-ci", "GitHub Actions workflow pipeline")),
        )
        assertEquals(
            SkillCategory.GODOT_3D,
            SkillCategorizer.categorize(skill("godot-release", "Godot 4 GDScript and Blender 3D export")),
        )
        assertEquals(
            SkillCategory.ARCHITECTURE_TESTING,
            SkillCategorizer.categorize(skill("test-first", "Write JUnit tests and debug architecture")),
        )
        assertEquals(
            SkillCategory.GENERAL,
            SkillCategorizer.categorize(skill("misc-notes", "Simple note taking helper")),
        )
    }

    @Test
    fun rankerPrioritizesStackRelevantAndHighScoringSkillsForRepoContext() {
        val compose = skill("android-compose", "Jetpack Compose UI", usage = 12, ciOk = 9, ciTotal = 10)
        val gradle = skill("gradle-build", "Kotlin Gradle optimization", usage = 8, ciOk = 7, ciTotal = 8)
        val godot = skill("godot-3d", "Godot GDScript 3D scenes", usage = 15, ciOk = 14, ciTotal = 15)
        val general = skill("notes", "General notes", usage = 1)

        val top = SkillRanker.topForContext(
            skills = listOf(godot, general, gradle, compose),
            repoName = "Suarez1907/coder",
            files = listOf("app/build.gradle.kts", "app/src/main/java/MainActivity.kt"),
            dependencies = listOf("androidx.compose:compose-bom 2024.10.01"),
            limit = 2,
        )

        assertEquals(2, top.size)
        assertTrue(top.all { it.category == SkillCategory.ANDROID_COMPOSE || it.category == SkillCategory.KOTLIN_GRADLE })
        assertTrue(top.all { it.score in 0..100 })
        val catalog = SkillRanker.formatPrioritizedCatalog(top, limit = 2)
        assertNotNull(catalog)
        assertTrue(catalog!!.contains("android-compose"))
    }
}
