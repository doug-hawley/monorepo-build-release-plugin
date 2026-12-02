package io.github.doughawley.monorepo

import io.github.doughawley.monorepo.build.MonorepoBuildExtension
import io.github.doughawley.monorepo.build.git.LastSuccessfulBuildTagUpdater
import io.github.doughawley.monorepo.build.domain.MonorepoProjects
import io.github.doughawley.monorepo.build.domain.ProjectFileMapper
import io.github.doughawley.monorepo.build.domain.ProjectMetadataFactory
import io.github.doughawley.monorepo.build.domain.RootChangeImpactResolver
import io.github.doughawley.monorepo.build.git.GitChangedFilesDetector
import io.github.doughawley.monorepo.build.git.GitRepository
import io.github.doughawley.monorepo.build.task.PrintChangedProjectsTask
import io.github.doughawley.monorepo.release.MonorepoReleaseConfigExtension
import io.github.doughawley.monorepo.release.MonorepoReleaseExtension
import io.github.doughawley.monorepo.release.domain.Scope
import io.github.doughawley.monorepo.release.domain.SemanticVersion
import io.github.doughawley.monorepo.release.domain.TagPattern
import io.github.doughawley.monorepo.release.git.ReleaseBranchCreator
import io.github.doughawley.monorepo.release.task.ReleaseTask
import io.github.doughawley.monorepo.git.GitCommandExecutor
import io.github.doughawley.monorepo.release.git.GitReleaseExecutor
import io.github.doughawley.monorepo.release.git.GitTagScanner
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.logging.Logger

/**
 * Gradle plugin that combines change detection and per-project versioned tagging
 * for Gradle monorepos.
 */
class MonorepoBuildReleasePlugin : Plugin<Project> {

    private companion object {
        const val TASK_GROUP = "monorepo"
    }

    override fun apply(project: Project) {
        if (project.gradle.startParameter.isConfigurationCacheRequested) {
            throw GradleException(
                "monorepo-build-release-plugin is incompatible with the Gradle configuration cache " +
                "because it executes git commands during the configuration phase. " +
                "Set org.gradle.configuration-cache=false in your gradle.properties."
            )
        }

        // Register the root-level monorepo extension on the root project to ensure it's shared
        val rootExtension = if (project == project.rootProject) {
            project.extensions.create("monorepo", MonorepoExtension::class.java)
        } else {
            project.rootProject.extensions.findByType(MonorepoExtension::class.java)
                ?: project.rootProject.extensions.create("monorepo", MonorepoExtension::class.java)
        }
        val rootBuildExtension = rootExtension.build
        val rootReleaseExtension = rootExtension.release

        // Register per-project extension on every subproject
        if (project == project.rootProject) {
            project.subprojects.forEach { subproject ->
                subproject.extensions.create("monorepoProject", MonorepoProjectExtension::class.java)
            }
        }

        // Register per-subproject release tasks eagerly so that build scripts can configure
        // them during their own configuration phase.
        project.subprojects.forEach { sub ->
            val projectExtension = sub.extensions.findByType(MonorepoProjectExtension::class.java)
                ?: sub.extensions.create("monorepoProject", MonorepoProjectExtension::class.java)
            registerReleaseTasks(sub, rootReleaseExtension, projectExtension.release)
        }

        // Register per-subproject buildChanged tasks eagerly.
        // The build and upstream dependency wiring happens later in projectsEvaluated
        // because grouping projects (e.g. :apps, :modules) may not have a build task.
        project.subprojects.forEach { sub ->
            sub.tasks.register("buildChanged").configure {
                group = TASK_GROUP
                description = "Builds this project and runs build on any changed upstream dependencies"
            }
        }

        // Compute metadata in configuration phase after ALL projects are evaluated.
        // Under --parallel, multiple threads may fire this callback concurrently.
        // computationGuard.compareAndSet(false, true) ensures only the first thread proceeds.
        project.gradle.projectsEvaluated {
            if (rootBuildExtension.computationGuard.compareAndSet(false, true)) {
                validateGitPrerequisites(project.rootProject)
                try {
                    val resolvedRef = resolveBaseRef(project.rootProject, rootExtension)
                    rootBuildExtension.resolvedBaseRef = resolvedRef

                    val gitRepository = GitRepository(project.rootProject.rootDir, project.logger)
                    if (resolvedRef != null) {
                        val resolvedCommit = gitRepository.resolveCommit(resolvedRef)
                        rootBuildExtension.resolvedBaseCommit = resolvedCommit
                    }

                    if (isChangeDetectionRun(project)) {
                        if (resolvedRef != null) {
                            project.logger.lifecycle("Change detection baseline: $resolvedRef (${rootBuildExtension.resolvedBaseCommit})")
                        } else {
                            project.logger.lifecycle("Change detection baseline: none (all projects treated as changed)")
                        }
                    }

                    computeMetadata(project.rootProject, rootBuildExtension, resolvedRef)

                    if (isChangeDetectionRun(project)) {
                        val affectedProjects = rootBuildExtension.allAffectedProjects
                        if (affectedProjects.isEmpty()) {
                            project.logger.lifecycle("No projects have changed - nothing to build")
                        } else {
                            project.logger.lifecycle("Affected projects: ${affectedProjects.joinToString(", ")}")
                        }
                    }

                    wireDependsOn(project, "buildChanged", rootBuildExtension.allAffectedProjects)
                    wirePerProjectBuildChanged(project, rootBuildExtension)
                    rootBuildExtension.metadataComputed = true
                    project.logger.debug("Changed project metadata computed successfully in configuration phase")
                } catch (e: GradleException) {
                    throw e
                } catch (e: Exception) {
                    throw GradleException(
                        "Failed to compute changed project metadata in configuration phase: ${e.message}",
                        e
                    )
                }
            }
        }

        // Marks the hand-off from this plugin's configuration-phase work (above) to
        // Gradle's own task-graph assembly and execution. This plugin has no code running
        // between "Selected primary task" and the first task starting — if a build appears
        // to stall there, this line's absence shows the stall is inside Gradle itself
        // (realizing lazily-registered tasks reachable via dependsOn/finalizedBy, or
        // resolving their dependencies), not in this plugin.
        project.gradle.taskGraph.whenReady(Action<TaskExecutionGraph> {
            if (isChangeDetectionRun(project)) {
                project.logger.lifecycle("Task graph ready: ${allTasks.size} task(s) scheduled for execution")
            }
        })

        // ── Build tasks ──────────────────────────────────────────────────────────

        project.tasks.register("printChanged", PrintChangedProjectsTask::class.java).configure {
            group = TASK_GROUP
            description = "Detects which projects have changed based on git history"
            buildExtension = rootBuildExtension
        }

        project.tasks.register("buildChanged").configure {
            group = TASK_GROUP
            description = "Builds only the projects that have been affected by changes"
            val ext = rootBuildExtension
            doLast {
                if (!ext.metadataComputed) {
                    throw IllegalStateException(
                        "Changed project metadata was not computed in the configuration phase. " +
                        "Possible causes: the plugin was not applied to the root project, " +
                        "or an error occurred during project evaluation. " +
                        "Re-run with --info or --debug for more details."
                    )
                }
            }
        }

        // ── Aggregate release task ────────────────────────────────────────────

        project.tasks.register("releaseChanged").configure {
            group = TASK_GROUP
            description = "Builds changed projects and creates release branches"
            dependsOn("buildChanged")
            val buildExt = rootBuildExtension
            val releaseExt = rootReleaseExtension
            val ext = rootExtension
            val rootDir = project.rootProject.rootDir
            val rootProject = project.rootProject
            doLast {
                if (!buildExt.metadataComputed) {
                    throw IllegalStateException(
                        "Changed project metadata was not computed in the configuration phase."
                    )
                }

                // Branch guard: must be on primaryBranch
                val executor = GitCommandExecutor(logger)
                val releaseExecutor = GitReleaseExecutor(rootDir, executor, logger)
                val currentBranch = releaseExecutor.currentBranch()
                if (currentBranch != ext.primaryBranch) {
                    throw GradleException(
                        "releaseChanged must run on '${ext.primaryBranch}', " +
                        "but the current branch is '$currentBranch'."
                    )
                }

                // Collect opted-in changed projects
                val changedProjects = buildExt.allAffectedProjects
                val optedInProjects = mutableMapOf<String, String>()
                val minimumVersions = mutableMapOf<String, SemanticVersion>()
                for (projectPath in changedProjects) {
                    val targetProject = rootProject.findProject(projectPath) ?: continue
                    val projectExt = targetProject.extensions.findByType(MonorepoProjectExtension::class.java)
                        ?: continue
                    if (!projectExt.release.enabled) continue
                    val tagPrefix = projectExt.release.tagPrefix
                        ?: TagPattern.deriveProjectTagPrefix(projectPath)
                    optedInProjects[projectPath] = tagPrefix

                    val minVersionStr = projectExt.release.minimumVersion
                    if (minVersionStr != null) {
                        val parsed = SemanticVersion.parse(minVersionStr)
                            ?: throw GradleException(
                                "Invalid minimumVersion '$minVersionStr' for project $projectPath. " +
                                "Must be a valid semver string (e.g., '1.2.3')."
                            )
                        minimumVersions[projectPath] = parsed
                    }
                }

                val tagUpdater = LastSuccessfulBuildTagUpdater(rootDir, executor, logger)

                if (changedProjects.isEmpty()) {
                    logger.lifecycle("No projects have changed — nothing to do")
                    tagUpdater.updateTag(buildExt.lastSuccessfulBuildTag)
                    return@doLast
                }

                if (optedInProjects.isEmpty()) {
                    logger.lifecycle("No opted-in changed projects — nothing to release")
                    tagUpdater.updateTag(buildExt.lastSuccessfulBuildTag)
                    return@doLast
                }

                // Resolve scope
                val scope = Scope.fromString(releaseExt.primaryBranchScope)
                    ?: throw GradleException(
                        "Invalid primaryBranchScope: '${releaseExt.primaryBranchScope}'. " +
                        "Must be one of: major, minor"
                    )
                if (scope == Scope.PATCH) {
                    throw GradleException(
                        "Cannot use primaryBranchScope 'patch'. Use 'minor' or 'major'."
                    )
                }

                // Create release branches
                val tagScanner = GitTagScanner(rootDir, executor)
                val releaseCreator = ReleaseBranchCreator(releaseExecutor, tagScanner, logger)
                releaseCreator.releaseProjects(optedInProjects, releaseExt.globalTagPrefix, scope, minimumVersions)

                // Update last-successful-build tag
                tagUpdater.updateTag(buildExt.lastSuccessfulBuildTag)
            }
        }

        project.logger.info("Monorepo Build & Release Plugin applied to ${project.name}")
    }

    /**
     * Resolves the base ref for change detection.
     *
     * The baseline depends on which task the user requested:
     * - If `releaseChanged` is requested (CI release build) →
     *   fetch the last-successful-build tag from origin (many CI environments
     *   do not fetch tags by default), then use it; if the tag does not exist,
     *   return null so all projects are treated as changed (the first build on
     *   main has no prior successful build to compare against)
     * - Otherwise (local dev / PR build) → use `origin/{primaryBranch}` directly
     *
     * If the chosen ref does not exist, returns null (all projects treated as changed).
     */
    private fun resolveBaseRef(project: Project, rootExtension: MonorepoExtension): String? {
        val buildExtension = rootExtension.build
        val gitRepository = GitRepository(project.rootDir, project.logger)
        val tag = buildExtension.lastSuccessfulBuildTag
        val primaryBranch = rootExtension.primaryBranch
        val remoteBranch = "origin/$primaryBranch"

        val requestedTasks = project.gradle.startParameter.taskNames
        val isReleaseRun = requestedTasks.any { taskName ->
            taskName == "releaseChanged" ||
            taskName == ":releaseChanged"
        }

        if (isReleaseRun) {
            // Fetch the tag from origin before checking locally.
            // Many CI environments (e.g. actions/checkout@v4) do not fetch tags
            // by default, so this ensures the tag is available if it exists on the remote.
            gitRepository.fetchTag("origin", tag)

            if (gitRepository.refExists(tag)) {
                project.logger.debug("Using last-successful-build tag '$tag' as base ref")
                return tag
            }
            project.logger.lifecycle(
                "Tag '$tag' not found — no baseline exists. " +
                "All projects will be treated as changed."
            )
            return null
        }

        val targetBranch = project.findProperty("monorepo.targetBranch") as? String
        if (targetBranch != null) {
            val remoteRef = if (targetBranch.startsWith("origin/")) targetBranch else "origin/$targetBranch"
            if (!gitRepository.refExists(remoteRef)) {
                val branchName = if (targetBranch.startsWith("origin/")) {
                    targetBranch.removePrefix("origin/")
                } else {
                    targetBranch
                }
                try {
                    gitRepository.fetchBranch("origin", branchName)
                } catch (e: Exception) {
                    project.logger.debug("Could not fetch '$branchName' from origin: ${e.message}")
                }
            }
            if (gitRepository.refExists(remoteRef)) {
                project.logger.debug("Using target branch '$remoteRef' as base ref (from -Pmonorepo.targetBranch)")
                return remoteRef
            }
            project.logger.lifecycle(
                "'$remoteRef' (from -Pmonorepo.targetBranch) is not available — no baseline exists. " +
                "All projects will be treated as changed."
            )
            return null
        }

        if (!gitRepository.refExists(remoteBranch)) {
            // Many CI environments (e.g. Vela) only fetch the ref being built,
            // so the remote-tracking branch may not exist locally. Fetch it.
            try {
                gitRepository.fetchBranch("origin", primaryBranch)
            } catch (e: Exception) {
                project.logger.debug("Could not fetch '$primaryBranch' from origin: ${e.message}")
            }
        }
        if (gitRepository.refExists(remoteBranch)) {
            project.logger.debug("Using '$remoteBranch' as base ref")
            return remoteBranch
        }

        project.logger.lifecycle(
            "'$remoteBranch' is not available — no baseline exists. " +
            "All projects will be treated as changed."
        )
        return null
    }

    /**
     * Returns true if the requested tasks include a change-detection task
     * whose output benefits from a visible baseline log message.
     */
    private fun isChangeDetectionRun(project: Project): Boolean {
        return project.gradle.startParameter.taskNames.any { taskName ->
            taskName == "printChanged" || taskName == ":printChanged" ||
            taskName == "buildChanged" || taskName == ":buildChanged" ||
            taskName.endsWith(":buildChanged") ||
            taskName == "releaseChanged" || taskName == ":releaseChanged"
        }
    }

    /**
     * Wires dependsOn from a build-aggregation task to the build tasks of all affected projects.
     */
    private fun wireDependsOn(project: Project, taskName: String, affectedProjects: Set<String>) {
        val buildChangedTask = project.tasks.named(taskName)
        affectedProjects.forEach { projectPath ->
            val targetProject = project.rootProject.findProject(projectPath)
            if (targetProject != null) {
                val buildTask = findBuildTaskTimed(project.logger, targetProject, projectPath)
                if (buildTask != null) {
                    buildChangedTask.configure {
                        dependsOn(buildTask)
                    }
                } else {
                    project.logger.warn("No build task found for $projectPath")
                }
            } else {
                project.logger.warn("Project not found: $projectPath")
            }
        }
    }

    /**
     * Wires each subproject's buildChanged task to depend on the build task
     * of any changed transitive upstream dependency.
     */
    private fun wirePerProjectBuildChanged(project: Project, buildExtension: MonorepoBuildExtension) {
        val affectedProjects = buildExtension.allAffectedProjects
        val monorepoProjects = buildExtension.monorepoProjects

        project.subprojects.forEach { sub ->
            val buildChangedTask = sub.tasks.findByName("buildChanged") ?: return@forEach

            // Wire the project's own build task only when it has changes
            val ownBuildTask = findBuildTaskTimed(project.logger, sub, sub.path)
            if (ownBuildTask != null && affectedProjects.contains(sub.path)) {
                buildChangedTask.dependsOn(ownBuildTask)
            }

            val metadata = monorepoProjects.findProjectByName(sub.path) ?: return@forEach
            val transitiveDeps = metadata.getTransitiveDependencies()
            val changedUpstreamDeps = transitiveDeps.intersect(affectedProjects)

            changedUpstreamDeps.forEach { depPath ->
                val depProject = project.rootProject.findProject(depPath)
                if (depProject != null) {
                    val buildTask = findBuildTaskTimed(project.logger, depProject, depPath)
                    if (buildTask != null) {
                        buildChangedTask.dependsOn(buildTask)
                    }
                }
            }
        }
    }

    /**
     * Runs [block], logging its elapsed time at debug level so a slow or stalled
     * configuration-phase step in a large monorepo is attributable to a specific phase
     * instead of only showing up as silence.
     */
    private fun <T> timed(logger: Logger, label: String, block: () -> T): T {
        logger.debug("$label: starting")
        val start = System.currentTimeMillis()
        val result = block()
        logger.debug("$label: completed in ${System.currentTimeMillis() - start}ms")
        return result
    }

    /**
     * Realizes a project's lazily-registered "build" task, logging before and after so a
     * hang inside that task's own registration block (e.g. heavy logic in the consuming
     * project's build script) is pinpointed to the exact project, rather than only showing
     * up as silence after the fact.
     */
    private fun findBuildTaskTimed(logger: Logger, target: Project, projectPath: String): Task? {
        logger.debug("Realizing 'build' task for $projectPath")
        val start = System.currentTimeMillis()
        val buildTask = target.tasks.findByName("build")
        logger.debug("Realized 'build' task for $projectPath in ${System.currentTimeMillis() - start}ms")
        return buildTask
    }

    /**
     * Computes changed project metadata.
     * Called during the configuration phase to ensure all dependencies are fully resolved.
     */
    internal fun computeMetadata(project: Project, extension: MonorepoBuildExtension, resolvedBaseRef: String?) {
        val logger = project.logger

        logger.info("Computing changed project metadata...")
        logger.info("Resolved base ref: $resolvedBaseRef")
        logger.info("Include untracked: ${extension.includeUntracked}")

        val gitRepository = GitRepository(project.rootDir, logger)
        val gitDetector = GitChangedFilesDetector(logger, gitRepository)
        val projectMapper = ProjectFileMapper()
        val metadataFactory = ProjectMetadataFactory(logger)

        val changedFiles = timed(logger, "Git change detection") {
            gitDetector.getChangedFiles(resolvedBaseRef, extension.includeUntracked, extension.excludePatterns)
        }

        val monorepoProjects = timed(logger, "File-to-project mapping and dependency graph build") {
            val changedFilesMap = projectMapper.mapChangedFilesToProjects(project.rootProject, changedFiles)
            val filteredChangedFilesMap = applyPerProjectExcludes(project.rootProject, changedFilesMap, logger)
            val metadataMap = metadataFactory.buildProjectMetadataMap(project.rootProject, filteredChangedFilesMap)
            MonorepoProjects(metadataMap.values.toList())
        }
        extension.monorepoProjects = monorepoProjects

        val allAffectedProjects = timed(logger, "Affected-set filtering") {
            computeAffectedProjects(project.rootProject, monorepoProjects, extension.additionalRootAffectsAllPatterns, logger)
        }
        extension.allAffectedProjects = allAffectedProjects

        logger.info("Changed files count: ${changedFiles.size}")
        logger.info("All affected projects (including dependents): ${allAffectedProjects.joinToString(", ").ifEmpty { "none" }}")
    }

    /**
     * Computes the set of affected project paths, treating every project as affected when a
     * root-level change matches [RootChangeImpactResolver]'s build-configuration allow-list
     * (e.g. settings.gradle.kts, a version catalog, buildSrc) — see issue #205.
     */
    private fun computeAffectedProjects(
        rootProject: Project,
        monorepoProjects: MonorepoProjects,
        extraRootAffectsAllPatterns: List<String>,
        logger: Logger
    ): Set<String> {
        val changedPaths = monorepoProjects.getChangedProjectPaths()
        val rootMetadata = monorepoProjects.findProjectByName(":")
        val triggeringRootFiles = RootChangeImpactResolver.triggeringFiles(
            rootMetadata?.changedFiles.orEmpty(),
            extraRootAffectsAllPatterns
        )

        if (triggeringRootFiles.isNotEmpty()) {
            logger.lifecycle(
                "Root-level build configuration changed (${triggeringRootFiles.joinToString(", ")}) — " +
                "treating all projects as affected."
            )
        }

        val candidatePaths = if (triggeringRootFiles.isNotEmpty()) monorepoProjects.getAllProjectPaths() else changedPaths
        return candidatePaths
            .filter { path ->
                path != ":" && hasBuildFile(rootProject, path).also { hasBuild ->
                    if (!hasBuild) {
                        logger.debug("Excluding $path from affected projects: no build file found")
                    }
                }
            }
            .toSet()
    }

    /**
     * Applies per-project exclude patterns to filter files from the changed files map.
     */
    private fun applyPerProjectExcludes(
        rootProject: Project,
        changedFilesMap: Map<String, List<String>>,
        logger: Logger
    ): Map<String, List<String>> {
        return changedFilesMap.mapValues { (projectPath, files) ->
            val targetProject = rootProject.findProject(projectPath)
            val ext = targetProject?.extensions?.findByType(MonorepoProjectExtension::class.java)
            val patterns = ext?.build?.excludePatterns?.map { Regex(it) } ?: emptyList()
            if (patterns.isEmpty()) {
                files
            } else {
                val projectRelPath = targetProject
                    ?.projectDir?.relativeTo(rootProject.rootDir)?.path?.replace('\\', '/')
                    ?: ""
                files.filterNot { file ->
                    val localFile = if (projectRelPath.isNotEmpty() && file.startsWith("$projectRelPath/")) {
                        file.removePrefix("$projectRelPath/")
                    } else {
                        file
                    }
                    patterns.any { pattern -> localFile.matches(pattern) }
                }.also { filtered ->
                    val excluded = files.size - filtered.size
                    if (excluded > 0) {
                        logger.debug("[$projectPath] Per-project excludes removed $excluded file(s)")
                    }
                }
            }
        }
    }

    /**
     * Checks if a project has a build file (build.gradle or build.gradle.kts).
     */
    private fun hasBuildFile(rootProject: Project, projectPath: String): Boolean {
        val targetProject = rootProject.findProject(projectPath) ?: return false
        val projectDir = targetProject.projectDir
        return projectDir.resolve("build.gradle.kts").exists() ||
               projectDir.resolve("build.gradle").exists()
    }

    private fun registerReleaseTasks(
        sub: Project,
        rootExtension: MonorepoReleaseExtension,
        config: MonorepoReleaseConfigExtension
    ) {
        val executor = GitCommandExecutor(sub.logger)
        val scanner = GitTagScanner(sub.rootProject.rootDir, executor)
        val releaseExecutor = GitReleaseExecutor(sub.rootProject.rootDir, executor, sub.logger)

        sub.tasks.register("release", ReleaseTask::class.java) {
            group = TASK_GROUP
            description = "Creates a versioned git tag for this project"
            this.rootExtension = rootExtension
            this.projectConfig = config
            this.gitTagScanner = scanner
            this.gitReleaseExecutor = releaseExecutor
            this.projectPath = sub.path
            this.buildDir.set(sub.layout.buildDirectory)
            this.releaseScopeProperty = sub.findProperty("release.scope") as? String
            dependsOn("build", "buildChanged")
        }
    }

    /**
     * Validates that git is installed and the project is inside a git repository.
     * Called early in [apply] to produce clear error messages instead of letting
     * opaque ProcessBuilder failures surface later during change detection.
     */
    private fun validateGitPrerequisites(project: Project) {
        val executor = GitCommandExecutor(project.logger)
        val versionResult = executor.executeSilently(project.rootDir, "--version")
        if (!versionResult.success) {
            throw GradleException(
                "git is not installed or not on PATH. " +
                "The monorepo-build-release-plugin requires git to detect changes. " +
                "Install git and ensure it is available on your system PATH."
            )
        }

        val gitRepository = GitRepository(project.rootDir, project.logger)
        if (!gitRepository.isRepository()) {
            throw GradleException(
                "The project root '${project.rootDir}' is not inside a git repository. " +
                "The monorepo-build-release-plugin requires a git repository to detect changes. " +
                "Initialize a repository with 'git init'."
            )
        }
    }
}
