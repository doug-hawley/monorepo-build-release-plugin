package io.github.doughawley.monorepo.build.domain

/**
 * Decides whether a set of root-level changed files (files outside any subproject directory)
 * should cause every project to be treated as affected.
 *
 * Deliberately an allow-list rather than a deny-list: "things Gradle treats as build-wide
 * configuration" is a small, closed set dictated by Gradle's own architecture, whereas "things
 * people put at repo root" (CI config, lint config, docs, etc.) is unbounded and keeps growing
 * over a repo's life. A deny-list of "noise" would permanently chase that open-ended category.
 */
object RootChangeImpactResolver {

    private val DEFAULT_AFFECTS_ALL_PATTERNS = listOf(
        "settings\\.gradle(\\.kts)?",
        "build\\.gradle(\\.kts)?",
        "gradle\\.properties",
        "gradle/libs\\.versions\\.toml",
        "buildSrc/.*",
        "gradle/wrapper/.*"
    )

    /**
     * Returns the subset of [rootChangedFiles] that match the built-in default list or
     * [additionalPatterns], i.e. the files that should cause every project to be treated
     * as affected. Empty when none match.
     */
    fun triggeringFiles(rootChangedFiles: List<String>, additionalPatterns: List<String>): List<String> {
        val patterns = (DEFAULT_AFFECTS_ALL_PATTERNS + additionalPatterns).map { it.toRegex() }
        return rootChangedFiles.filter { file -> patterns.any { pattern -> pattern.matches(file) } }
    }
}
