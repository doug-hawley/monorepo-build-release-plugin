package io.github.doughawley.monorepo.build.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe

class RootChangeImpactResolverTest : FunSpec({

    context("default build-configuration patterns") {
        listOf(
            "settings.gradle.kts",
            "settings.gradle",
            "build.gradle.kts",
            "build.gradle",
            "gradle.properties",
            "gradle/libs.versions.toml",
            "buildSrc/src/main/kotlin/Convention.kt",
            "gradle/wrapper/gradle-wrapper.properties"
        ).forEach { file ->
            test("'$file' triggers affects-all") {
                // given / when
                val result = RootChangeImpactResolver.triggeringFiles(
                    rootChangedFiles = listOf(file),
                    additionalPatterns = emptyList()
                )

                // then
                result shouldContainExactly listOf(file)
            }
        }
    }

    context("common non-build root files") {
        listOf(
            "README.md",
            ".github/workflows/ci.yml",
            "LICENSE",
            "docs/foo.md"
        ).forEach { file ->
            test("'$file' does not trigger affects-all") {
                // given / when
                val result = RootChangeImpactResolver.triggeringFiles(
                    rootChangedFiles = listOf(file),
                    additionalPatterns = emptyList()
                )

                // then
                result.shouldBeEmpty()
            }
        }
    }

    context("near-miss strings do not false-positive (full-string match, not substring)") {
        listOf(
            "settings.gradle.kts.bak",
            "my-build.gradle.kts"
        ).forEach { file ->
            test("'$file' does not trigger affects-all") {
                // given / when
                val result = RootChangeImpactResolver.triggeringFiles(
                    rootChangedFiles = listOf(file),
                    additionalPatterns = emptyList()
                )

                // then
                result.shouldBeEmpty()
            }
        }
    }

    test("additionalPatterns extends the default list") {
        // given: a custom composite-build convention-plugin directory, not covered by defaults
        val file = "build-logic/src/main/kotlin/Convention.kt"

        // when
        val result = RootChangeImpactResolver.triggeringFiles(
            rootChangedFiles = listOf(file),
            additionalPatterns = listOf("build-logic/.*")
        )

        // then
        result shouldContainExactly listOf(file)
    }

    test("a pattern in neither the default nor additional list does not trigger") {
        // given / when
        val result = RootChangeImpactResolver.triggeringFiles(
            rootChangedFiles = listOf("build-logic/src/main/kotlin/Convention.kt"),
            additionalPatterns = listOf("totally-unrelated/.*")
        )

        // then
        result.shouldBeEmpty()
    }

    test("a mixed list of matching and non-matching files triggers and returns only the matching subset") {
        // given
        val files = listOf("README.md", "settings.gradle.kts", ".github/workflows/ci.yml", "gradle.properties")

        // when
        val result = RootChangeImpactResolver.triggeringFiles(
            rootChangedFiles = files,
            additionalPatterns = emptyList()
        )

        // then
        result shouldContainExactly listOf("settings.gradle.kts", "gradle.properties")
    }

    test("empty input returns empty list") {
        // given / when
        val result = RootChangeImpactResolver.triggeringFiles(
            rootChangedFiles = emptyList(),
            additionalPatterns = emptyList()
        )

        // then
        result.shouldBeEmpty()
    }
})
