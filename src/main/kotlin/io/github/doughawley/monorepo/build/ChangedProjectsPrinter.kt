package io.github.doughawley.monorepo.build

import io.github.doughawley.monorepo.build.domain.MonorepoProjects

/**
 * Formats the changed-projects report as a string.
 *
 * Responsible solely for formatting; callers supply the header and the domain
 * object, and decide how to output the result.
 */
class ChangedProjectsPrinter {

    /**
     * Builds the changed-projects report string.
     *
     * @param header The first line of the report (e.g. "Changed projects:" or "Changed projects (since abc123):")
     * @param monorepoProjects All monorepo projects with their metadata and change information
     * @param allAffectedProjects The actual affected-set `buildChanged`/`releaseChanged` will use. When this is
     *        larger than what the dependency graph alone would show — i.e. a root-level build-configuration
     *        change forced every project to be treated as affected (see issue #205) — a trailing note is
     *        appended so the report doesn't understate what will actually be built/released.
     * @return The formatted report string ready to be passed to a logger
     */
    fun buildReport(
        header: String,
        monorepoProjects: MonorepoProjects,
        allAffectedProjects: Set<String> = emptySet()
    ): String {
        val changedProjectPaths = monorepoProjects.getChangedProjectPaths().toSet()
        if (changedProjectPaths.isEmpty()) {
            return "No projects have changed."
        }

        val directlyChangedPaths = monorepoProjects.getProjectsWithDirectChanges()
            .map { it.fullyQualifiedName }
            .toSet()

        val directlyChanged = directlyChangedPaths.sorted()
        val transitivelyAffected = changedProjectPaths
            .filter { it !in directlyChangedPaths }
            .sorted()

        val sb = StringBuilder()
        sb.appendLine(header)
        sb.appendLine()
        directlyChanged.forEach { projectPath ->
            sb.appendLine("  ${displayPath(projectPath)}")
        }

        if (transitivelyAffected.isNotEmpty()) {
            sb.appendLine()
            val maxPathLen = transitivelyAffected.maxOf { displayPath(it).length }
            transitivelyAffected.forEach { projectPath ->
                val via = monorepoProjects.projects.find { it.fullyQualifiedName == projectPath }
                    ?.dependencies
                    ?.filter { it.hasChanges() }
                    ?.map { displayPath(it.fullyQualifiedName) }
                    ?.sorted()
                    ?.joinToString(", ")
                    .orEmpty()
                val annotation = if (via.isNotEmpty()) "  (affected via $via)" else ""
                sb.appendLine("  ${displayPath(projectPath).padEnd(maxPathLen)}$annotation")
            }
        }

        if (":" in directlyChangedPaths && allAffectedProjects.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine(
                "Root-level build configuration changed — all ${allAffectedProjects.size} " +
                "project(s) will be treated as affected for buildChanged/releaseChanged."
            )
        }

        return sb.toString().trimEnd()
    }

    private fun displayPath(path: String): String {
        return if (path == ":") ": (root)" else path
    }
}
