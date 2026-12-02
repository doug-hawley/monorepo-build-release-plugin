package io.github.doughawley.monorepo.build.functional

import io.github.doughawley.monorepo.build.functional.StandardTestProject.Files
import io.github.doughawley.monorepo.build.functional.StandardTestProject.Projects
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.gradle.testkit.runner.TaskOutcome

/**
 * Functional tests for the printChanged task.
 */
class PrintChangedFunctionalTest : FunSpec({
    val testProjectListener = extension(TestProjectListener())

    // --- Detection scenarios (formerly branch-mode) ---

    test("plugin detects changed library and all dependent projects") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.COMMON_LIB_SOURCE, "\n// Added comment")
        project.commitAll("Change common-lib")
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 5
        changedProjects shouldContainAll setOf(
            Projects.COMMON_LIB,
            Projects.MODULE1,
            Projects.MODULE2,
            Projects.APP1,
            Projects.APP2
        )
        val directlyChanged = result.extractDirectlyChangedProjects()
        directlyChanged shouldHaveSize 1
        directlyChanged shouldContainAll setOf(Projects.COMMON_LIB)
    }

    test("plugin detects changed module and only its dependent apps") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE1_SOURCE, "\n// Modified module1")
        project.commitAll("Change module1")
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 2
        changedProjects shouldContainAll setOf(Projects.MODULE1, Projects.APP1)
    }

    test("plugin detects changed module2 affecting both apps") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE2_SOURCE, "\n// Modified module2")
        project.commitAll("Change module2")
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 3
        changedProjects shouldContainAll setOf(Projects.MODULE2, Projects.APP1, Projects.APP2)
    }

    test("plugin detects only leaf project when changed") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.APP1_SOURCE, "\n// Modified app")
        project.commitAll("Change app1")
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 1
        changedProjects shouldContainAll setOf(Projects.APP1)
    }

    test("plugin detects no changes when nothing modified") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        result.extractDirectlyChangedProjects() shouldBe emptySet()
        result.extractChangedProjects() shouldBe emptySet()
    }

    test("plugin detects multiple independent app changes") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.APP1_SOURCE, "\n// Modified app1")
        project.appendToFile(Files.APP2_SOURCE, "\n// Modified app2")
        project.commitAll("Change both apps")
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 2
        changedProjects shouldContainAll setOf(Projects.APP1, Projects.APP2)
    }

    test("plugin detects untracked files when includeUntracked is true") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.createNewFile(
            "common-lib/src/main/kotlin/com/example/NewFile.kt",
            """
            package com.example

            class NewFile
            """.trimIndent()
        )
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldContainAll setOf(
            Projects.COMMON_LIB,
            Projects.MODULE1,
            Projects.MODULE2,
            Projects.APP1,
            Projects.APP2
        )
    }

    test("plugin detects staged changes without committing") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE1_SOURCE, "\n// Staged change")
        project.stageFile(Files.MODULE1_SOURCE)
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldContainAll setOf(Projects.MODULE1, Projects.APP1)
    }

    test("plugin works with build.gradle.kts changes") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE2_BUILD, "\n// Build config change")
        project.commitAll("Change build config")
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldContainAll setOf(Projects.MODULE2, Projects.APP1, Projects.APP2)
    }

    test("plugin detects changes with :apps prefix") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE2_SOURCE, "\n// Changed")
        project.commitAll("Change module2")
        val result = project.runTask("printChanged")

        // then
        val changedProjects = result.extractChangedProjects()
        val changedApps = changedProjects.filter { it.startsWith(":apps") }
        changedApps shouldHaveSize 2
        changedApps shouldContainAll setOf(Projects.APP1, Projects.APP2)
    }

    test("plugin detects staged changes to multiple projects") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.COMMON_LIB_SOURCE, "\n// Staged common change")
        project.stageFile(Files.COMMON_LIB_SOURCE)
        project.appendToFile(Files.APP2_SOURCE, "\n// Staged app change")
        project.stageFile(Files.APP2_SOURCE)
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 5
        changedProjects shouldContainAll setOf(
            Projects.COMMON_LIB,
            Projects.MODULE1,
            Projects.MODULE2,
            Projects.APP1,
            Projects.APP2
        )
    }

    // --- origin/main baseline scenarios ---

    test("printChanged detects directly changed project using origin/main baseline") {
        // given
        val project = StandardTestProject.createAndInitialize(
            testProjectListener.getTestProjectDir(),
            withRemote = true
        )

        // Make a change to common-lib and commit
        project.appendToFile(Files.COMMON_LIB_SOURCE, "\n// Modified")
        project.commitAll("Modify common-lib")

        // when
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changed = result.extractChangedProjects()
        changed shouldContain Projects.COMMON_LIB
    }

    test("printChanged detects transitive dependents using origin/main baseline") {
        // given
        val project = StandardTestProject.createAndInitialize(
            testProjectListener.getTestProjectDir(),
            withRemote = true
        )

        project.appendToFile(Files.COMMON_LIB_SOURCE, "\n// Modified")
        project.commitAll("Modify common-lib")

        // when
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changed = result.extractChangedProjects()
        changed shouldContainAll setOf(
            Projects.COMMON_LIB,
            Projects.MODULE1,
            Projects.MODULE2,
            Projects.APP1,
            Projects.APP2
        )
    }

    test("printChanged only shows projects changed since origin/main") {
        // given
        val project = StandardTestProject.createAndInitialize(
            testProjectListener.getTestProjectDir(),
            withRemote = true
        )

        // Change common-lib, commit, and push to advance origin/main
        project.appendToFile(Files.COMMON_LIB_SOURCE, "\n// First change")
        project.commitAll("Modify common-lib")
        project.executeGitCommand("push", "origin", "main")

        // Change only module1 in a second commit (not pushed)
        project.appendToFile(Files.MODULE1_SOURCE, "\n// Second change")
        project.commitAll("Modify module1")

        // when: compare against origin/main — only module1 changes are newer
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changed = result.extractChangedProjects()
        changed shouldContain Projects.MODULE1
        changed shouldContain Projects.APP1
        changed shouldNotContain Projects.COMMON_LIB
    }

    test("printChanged reports which ref was used in output header") {
        // given
        val project = testProjectListener.createStandardProject()

        project.appendToFile(Files.MODULE1_SOURCE, "\n// Changed")
        project.commitAll("Change module1")

        // when
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        result.output shouldContain "Change detection baseline: origin/main ("
        result.output shouldContain "Changed projects (since origin/main @"
    }

    // --- Root-level build configuration (issue #205) ---
    // printChanged's report is derived from the dependency graph alone, independent of the
    // affected-set buildChanged/releaseChanged actually use. When a root-level build-
    // configuration change forces every project to be affected, the report says so explicitly
    // instead of understating what will actually be built/released.

    test("printChanged notes that all projects are affected when a root-level version catalog changes") {
        // given
        val project = testProjectListener.createStandardProject()
        project.createNewFile("gradle/libs.versions.toml", "[versions]\nfoo = \"1.0.0\"\n")
        project.commitAll("Bump a library version in the catalog")

        // when
        val result = project.runTask("printChanged")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        result.output shouldContain "Root-level build configuration changed"
        result.output shouldContain "all 6 project(s) will be treated as affected"
    }

    test("printChanged omits the all-affected note when a non-build root file changes") {
        // given
        val project = testProjectListener.createStandardProject()
        project.createNewFile("README.md", "# Test Project\n")
        project.commitAll("Update README")

        // when
        val result = project.runTask("printChanged")

        // then: root shows as changed (cosmetic), but no all-affected note
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        result.output shouldContain ": (root)"
        result.output shouldNotContain "Root-level build configuration changed"
    }

    // --- Cross-Gradle-version project dependency resolution ---
    // ProjectDependency.getDependencyProject() was removed in Gradle 9.0; its replacement,
    // getPath(), only exists from Gradle 8.11 onward. Neither method exists across the whole
    // 8.0-9.x range the plugin supports, so transitive dependency detection is pinned against
    // real Gradle distributions on both sides of that boundary here, rather than relying on
    // whichever Gradle version happens to build the plugin itself.

    test("plugin detects transitive dependents on Gradle 8.5 (pre-getPath)") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE1_SOURCE, "\n// Modified module1")
        project.commitAll("Change module1")
        val result = project.runTask("printChanged", gradleVersion = "8.5")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 2
        changedProjects shouldContainAll setOf(Projects.MODULE1, Projects.APP1)
    }

    test("plugin detects transitive dependents on Gradle 9.7.1 (post-getDependencyProject)") {
        // given
        val project = testProjectListener.createStandardProject()

        // when
        project.appendToFile(Files.MODULE1_SOURCE, "\n// Modified module1")
        project.commitAll("Change module1")
        val result = project.runTask("printChanged", gradleVersion = "9.7.1")

        // then
        result.task(":printChanged")?.outcome shouldBe TaskOutcome.SUCCESS
        val changedProjects = result.extractChangedProjects()
        changedProjects shouldHaveSize 2
        changedProjects shouldContainAll setOf(Projects.MODULE1, Projects.APP1)
    }
})
