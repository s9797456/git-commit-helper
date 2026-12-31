package com.caye.commithelper.action

import com.caye.commithelper.adapter.CommitContextAdapter
import com.caye.commithelper.collect.GitOps
import com.caye.commithelper.collect.RepoPath
import com.caye.commithelper.commitlint.CommitlintConfigLoader
import com.caye.commithelper.commitlint.CommitlintGate
import com.caye.commithelper.compose.ComposeSuggestions
import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.issue.IssueKeyExtractor
import com.caye.commithelper.notify.Notifier
import com.caye.commithelper.notify.OnboardingNotifier
import com.caye.commithelper.settings.CommitHelperSettings
import com.caye.commithelper.ui.CommitBoxSizing
import com.caye.commithelper.ui.ComposeCommitMessageDialog
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import java.io.File

/**
 * Compose Commit Message: an independent dialog that fills type / scope / subject / body /
 * breaking change / issue. Scope suggestions come from commitlint scope-enum when present,
 * otherwise from the changed files' top-level directories and recent commit subjects.
 * It only writes into the commit message box (after the usual replace/append confirmation)
 * and never commits or pushes.
 */
class ComposeCommitMessageAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val settings = CommitHelperSettings.getInstance()
        CommitActionVisibility.apply(
            e,
            settings.state.showComposeAction,
            "action.compose.text",
            "action.compose.description",
        )
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        OnboardingNotifier.onActionStarted(project)
        val context = CommitContextAdapter.read(project, e.dataContext)
        if (context.isEmpty && !CommitHelperSettings.getInstance().state.stagedOnly) {
            Notifier.warn(project, context.readFailure ?: CommitHelperBundle.message("error.noChangesChecked"))
            return
        }
        object : Task.Backgroundable(project, CommitHelperBundle.message("task.preparingCompose"), true) {
            override fun run(indicator: ProgressIndicator) {
                val settings = CommitHelperSettings.getInstance()
                val root = CommitlintGate.rootFor(project, context)
                val changedPaths = relativeChangedPaths(context, root)
                var subjects: List<String> = emptyList()
                var branch: String? = null
                val gitOps = GitOps.forPath(project, root)
                if (gitOps != null) {
                    subjects = try { gitOps.recentSubjects(100) } catch (_: Exception) { emptyList() }
                    branch = try { gitOps.branchName() } catch (_: Exception) { null }
                }
                val config = CommitlintConfigLoader.load(root, settings.state.commitTypes)
                val candidates = ComposeSuggestions.scopeCandidates(
                    scopeEnum = config.scopeEnum,
                    changedPaths = changedPaths,
                    recentSubjects = subjects,
                )
                val issue = IssueKeyExtractor.extractAny(branch, subjects).orEmpty()
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val dialog = ComposeCommitMessageDialog(
                        project = project,
                        typeOptions = settings.state.commitTypes.map { it.type }.filter { it.isNotBlank() },
                        scopeCandidates = candidates,
                        issuePrefill = issue,
                        config = config,
                        blockOnErrors = settings.state.blockOnValidationErrors,
                    )
                    if (!dialog.showAndGet()) return@invokeLater
                    try {
                        val text = dialog.message()
                        if (CommitMessageWriter.write(project, context.target, text, allowAppend = true)) {
                            CommitBoxSizing.afterWrite(context.messageComponent)
                        }
                    } catch (ex: Exception) {
                        LOG.warn("Commit Helper: could not write the composed message", ex)
                        Notifier.error(
                            project,
                            CommitHelperBundle.message(
                                "notification.writeFailed",
                                ex.message ?: ex.javaClass.simpleName,
                            ),
                        )
                    }
                }
            }
        }.queue()
    }

    private fun relativeChangedPaths(context: com.caye.commithelper.adapter.CommitContext, root: File?): List<String> {
        if (root == null) return emptyList()
        val paths = ArrayList<String>()
        for (change in context.includedChanges) {
            val file = change.afterRevision?.file ?: change.beforeRevision?.file ?: continue
            RepoPath.relativePath(root, file.ioFile)?.let { paths.add(it) }
        }
        for (file in context.unversionedFiles()) {
            RepoPath.relativePath(root, file)?.let { paths.add(it) }
        }
        return paths.distinct()
    }

    private companion object {
        private val LOG = Logger.getInstance(ComposeCommitMessageAction::class.java)
    }
}
