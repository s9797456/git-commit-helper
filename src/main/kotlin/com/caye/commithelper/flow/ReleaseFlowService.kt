package com.caye.commithelper.flow

import com.caye.commithelper.adapter.CommitContext
import com.caye.commithelper.collect.GitDiffService
import com.caye.commithelper.collect.GitRootLocator
import com.caye.commithelper.collect.RepoPath
import com.caye.commithelper.filter.DiffFilter
import com.caye.commithelper.llm.LlmClient
import com.caye.commithelper.llm.LlmProtocols
import com.caye.commithelper.model.FileChange
import com.caye.commithelper.service.CommitHelperService
import com.caye.commithelper.settings.ApiKeyStore
import com.caye.commithelper.settings.CommitHelperSettings
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import java.io.File

data class ReleasePreparation(
    val root: File,
    val commitMessage: String,
    val branchSuggestion: String,
    val tagSuggestion: TagSuggestion?,
    val localBranches: List<String>,
    val existingTags: List<String>,
    val remote: String,
    val warnings: List<String>,
)

class ReleaseFlowService(private val project: Project) {

    private val settings get() = CommitHelperSettings.getInstance()

    fun prepare(context: CommitContext, indicator: ProgressIndicator?, currentMessage: String): ReleasePreparation {
        val state = settings.state
        val root = resolveRoot(context) ?: throw IllegalStateException("Cannot locate the Git repository for this change.")
        val git = GitFlowGit(project, root)

        val files = collectFiles(context, root)
        if (files.isEmpty()) throw IllegalStateException("No changes are available for the release flow.")
        val filtered = DiffFilter.filter(
            files = files,
            maxLinesPerFile = state.maxLinesPerFile,
            maxTotalChars = state.maxTotalChars,
            extraExcludes = state.extraExcludes,
        )
        val promptDiff = filtered.diffText.ifBlank { filtered.fileListText }.take(12000)
        val warnings = ArrayList<String>()

        var message = currentMessage.trim()
        if (message.isBlank()) {
            val outcome = CommitHelperService(project).organize(context, indicator)
            message = outcome.text.trim()
            if (message.isBlank()) throw IllegalStateException(outcome.errorMessage ?: "Could not generate a commit message.")
            if (outcome.usedFallback && outcome.errorMessage != null) warnings.add(outcome.errorMessage)
        }

        val branches = git.localBranches()
        val tags = git.recentTags()
        val branchSuggestion = try {
            complete(ReleaseFlowPrompts.branchPrompt(message, promptDiff, state.branchExamples, branches))
                .let(ReleaseFlowPrompts::parseBranchName)
                ?.also { if (!ReleaseFlowPrompts.isValidBranchName(it)) warnings.add("LLM returned an invalid branch name; edit it before continuing.") }
                ?: ""
        } catch (e: Exception) {
            warnings.add("Branch suggestion unavailable: " + (e.message ?: e.javaClass.simpleName))
            ""
        }

        val tagSuggestion = try {
            if (state.tagRules.isBlank()) null else {
                val raw = complete(ReleaseFlowPrompts.tagPrompt(message, promptDiff, branchSuggestion, state.tagRules, tags))
                ReleaseFlowPrompts.parseTagSuggestion(raw)?.let { suggestion ->
                    if (suggestion.tagMessage.isBlank()) suggestion.copy(tagMessage = message.lines().firstOrNull().orEmpty())
                    else suggestion
                }
            }
        } catch (e: Exception) {
            warnings.add("Tag suggestion unavailable: " + (e.message ?: e.javaClass.simpleName))
            null
        }

        return ReleasePreparation(
            root = root,
            commitMessage = message,
            branchSuggestion = branchSuggestion,
            tagSuggestion = tagSuggestion,
            localBranches = branches,
            existingTags = tags,
            remote = git.defaultRemote(),
            warnings = warnings,
        )
    }

    fun execute(
        context: CommitContext,
        root: File,
        options: ReleaseOptions,
    ): ReleaseResult {
        val git = GitFlowGit(project, root)
        val completed = ArrayList<String>()
        val state = settings.state
        val branch = options.branchName.trim()
        if (!ReleaseFlowPrompts.isValidBranchName(branch)) return ReleaseResult(false, completed, "Invalid branch name: " + branch)
        if (git.localBranches().contains(branch)) return ReleaseResult(false, completed, "Branch already exists: " + branch)
        if (options.tag && !ReleaseFlowPrompts.isValidTagName(options.tagName.trim())) {
            return ReleaseResult(false, completed, "Invalid tag name: " + options.tagName)
        }
        if (options.tag && git.recentTags().contains(options.tagName.trim())) {
            return ReleaseResult(false, completed, "Tag already exists: " + options.tagName)
        }
        val mergeTarget = options.mergeTarget?.trim()?.takeIf { it.isNotEmpty() }
        if (mergeTarget != null && !options.tag) return ReleaseResult(false, completed, "A merge target requires the tag checkbox.")
        if (mergeTarget != null && !options.push) return ReleaseResult(false, completed, "A merge target requires the push checkbox.")
        if (mergeTarget != null && mergeTarget == branch) return ReleaseResult(false, completed, "Merge target cannot equal the new branch.")

        val created = git.createBranch(branch)
        if (!created.success) return ReleaseResult(false, completed, "Create branch failed: " + created.error)
        completed.add("branch " + branch)

        if (options.commit) {
            if (state.stagedOnly) {
                val c = git.commitStaged(options.commitMessage)
                if (!c.success) return ReleaseResult(false, completed, "Commit failed: " + c.error)
            } else {
                val paths = selectedRepoPaths(context, root)
                val c = git.commitSelected(paths, options.commitMessage)
                if (!c.success) return ReleaseResult(false, completed, "Commit failed: " + c.error)
            }
            completed.add("commit")
        }

        val remote = options.remote.trim().ifBlank { git.defaultRemote() }
        if (options.push && remote.isBlank()) return ReleaseResult(false, completed, "No Git remote is configured.")
        if (options.push) {
            val pushed = git.pushBranch(remote, branch)
            if (!pushed.success) return ReleaseResult(false, completed, "Push failed: " + pushed.error)
            completed.add("push " + remote + "/" + branch)
        }

        if (options.tag) {
            if (mergeTarget != null) {
                val co = git.checkout(mergeTarget)
                if (!co.success) return ReleaseResult(false, completed, "Checkout target failed: " + co.error)
                val merged = git.mergeNoFf(branch)
                if (!merged.success) return ReleaseResult(false, completed, "Merge failed (merge aborted): " + merged.error)
                val pushedTarget = git.pushBranch(remote, mergeTarget)
                if (!pushedTarget.success) return ReleaseResult(false, completed, "Push target failed: " + pushedTarget.error)
                completed.add("merge " + branch + " -> " + mergeTarget)
            }
            val tagged = git.tagAnnotated(options.tagName.trim(), options.tagMessage.trim())
            if (!tagged.success) return ReleaseResult(false, completed, "Create tag failed: " + tagged.error)
            if (remote.isBlank()) return ReleaseResult(false, completed, "No Git remote is configured.")
            val pushedTag = git.pushTag(remote, options.tagName.trim())
            if (!pushedTag.success) return ReleaseResult(false, completed, "Push tag failed: " + pushedTag.error)
            completed.add("tag " + options.tagName.trim())
        }

        return ReleaseResult(true, completed)
    }

    private fun complete(prompt: String): String {
        val state = settings.state
        val provider = state.provider
        val protocol = LlmProtocols.of(provider) ?: throw IllegalStateException("The LLM provider is Local only.")
        val apiKey = ApiKeyStore.get(provider).orEmpty()
        if (provider.requiresApiKey && apiKey.isBlank()) throw IllegalStateException("No API key configured.")
        return LlmClient(protocol, settings.configFor(provider), apiKey).complete(prompt)
    }

    private fun collectFiles(context: CommitContext, root: File): List<FileChange> {
        val state = settings.state
        return if (state.stagedOnly) {
            GitDiffService(project).collectStaged(root, state.includeDiff)
        } else {
            GitDiffService(project).collect(context.includedChanges, context.unversionedFiles(), state.includeDiff)
        }
    }

    private fun resolveRoot(context: CommitContext): File? {
        context.includedChanges.asSequence().mapNotNull { change ->
            (change.afterRevision?.file ?: change.beforeRevision?.file)?.ioFile?.parentFile
        }.mapNotNull { GitRootLocator.findRoot(it) }.firstOrNull()?.let { return it }
        context.unversionedFiles().asSequence().mapNotNull { GitRootLocator.findRoot(it.parentFile) }.firstOrNull()?.let { return it }
        return project.basePath?.let { GitRootLocator.findRoot(File(it)) }
    }

    private fun selectedRepoPaths(context: CommitContext, root: File): List<String> {
        val paths = ArrayList<String>()
        for (change in context.includedChanges) {
            val file = change.afterRevision?.file ?: change.beforeRevision?.file ?: continue
            RepoPath.relativePath(root, file.ioFile)?.let { paths.add(it) }
        }
        for (file in context.unversionedFiles()) RepoPath.relativePath(root, file)?.let { paths.add(it) }
        return paths.distinct()
    }
}
