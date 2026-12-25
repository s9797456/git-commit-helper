package com.caye.commithelper.flow

import com.intellij.openapi.project.Project
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import java.io.File

data class GitFlowResult(val success: Boolean, val output: String = "", val error: String = "")

/** Git write operations for the explicit 0.2.3 release flow. No operation is run implicitly. */
class GitFlowGit(private val project: Project, val root: File) {

    fun currentBranch(): String = run(GitCommand.REV_PARSE, "--abbrev-ref", "HEAD").output.trim()

    fun localBranches(): List<String> = run(GitCommand.BRANCH, "--format=%(refname:short)").output
        .lines().map { it.trim() }.filter { it.isNotBlank() }.distinct()

    fun recentTags(): List<String> = run(GitCommand.TAG, "--sort=-creatordate").output
        .lines().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(120)

    fun remotes(): List<String> = run(GitCommand.REMOTE).output.lines().map { it.trim() }.filter { it.isNotBlank() }

    fun defaultRemote(): String = remotes().firstOrNull { it == "origin" } ?: remotes().firstOrNull().orEmpty()

    fun createBranch(name: String): GitFlowResult = run(GitCommand.CHECKOUT, "-b", name)

    fun checkout(name: String): GitFlowResult = run(GitCommand.CHECKOUT, name)

    fun commitSelected(paths: List<String>, message: String): GitFlowResult {
        if (paths.isEmpty()) return GitFlowResult(false, error = "No selected file paths to commit.")
        if (message.isBlank()) return GitFlowResult(false, error = "Commit message is empty.")
        val stage = runArgs(GitCommand.ADD, listOf("-A", "--") + paths)
        if (!stage.success) return stage
        return runArgs(GitCommand.COMMIT, listOf("-m", message, "--") + paths)
    }

    fun commitStaged(message: String): GitFlowResult {
        if (message.isBlank()) return GitFlowResult(false, error = "Commit message is empty.")
        return run(GitCommand.COMMIT, "-m", message)
    }

    fun pushBranch(remote: String, branch: String): GitFlowResult {
        if (remote.isBlank() || branch.isBlank()) return GitFlowResult(false, error = "Remote and branch are required.")
        return run(GitCommand.PUSH, "-u", remote, branch)
    }

    fun mergeNoFf(sourceBranch: String): GitFlowResult {
        val merge = run(GitCommand.MERGE, "--no-ff", sourceBranch)
        if (!merge.success) {
            run(GitCommand.MERGE, "--abort")
        }
        return merge
    }

    fun tagAnnotated(name: String, message: String): GitFlowResult =
        run(GitCommand.TAG, "-a", name, "-m", message)

    fun pushTag(remote: String, name: String): GitFlowResult {
        if (remote.isBlank()) return GitFlowResult(false, error = "Remote is required.")
        return run(GitCommand.PUSH, remote, "refs/tags/" + name)
    }

    private fun run(command: GitCommand, vararg args: String): GitFlowResult = runArgs(command, args.toList())

    private fun runArgs(command: GitCommand, args: List<String>): GitFlowResult {
        val handler = GitLineHandler(project, root, command)
        handler.addParameters(*args.toTypedArray())
        return try {
            val result = Git.getInstance().runCommand(handler)
            GitFlowResult(
                success = result.success(),
                output = result.outputAsJoinedString,
                error = result.errorOutputAsJoinedString.ifBlank { result.outputAsJoinedString }.trim(),
            )
        } catch (e: Exception) {
            GitFlowResult(false, error = e.message ?: e.javaClass.simpleName)
        }
    }
}
