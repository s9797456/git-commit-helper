package com.caye.commithelper.action

import com.caye.commithelper.adapter.CommitContext
import com.caye.commithelper.adapter.CommitContextAdapter
import com.caye.commithelper.adapter.CommitMessageTarget
import com.caye.commithelper.collect.GitOps
import com.caye.commithelper.collect.GitRootLocator
import com.caye.commithelper.commitlint.CommitMessageLintRegistry
import com.caye.commithelper.commitlint.CommitlintGate
import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.issue.IssueKeyExtractor
import com.caye.commithelper.model.ExtraContext
import com.caye.commithelper.notify.Notifier
import com.caye.commithelper.notify.OnboardingNotifier
import com.caye.commithelper.service.ChangelogOutcome
import com.caye.commithelper.service.CommitHelperService
import com.caye.commithelper.service.GenerationOutcome
import com.caye.commithelper.settings.CommitHelperSettings
import com.caye.commithelper.ui.ChangelogDialog
import com.caye.commithelper.ui.CommitBoxSizing
import com.caye.commithelper.ui.ExtraContextDialog
import com.caye.commithelper.ui.PreviewDialog
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import java.io.File

/** Writes the generated text into the commit message box, asking first when it is not empty. */
object CommitMessageWriter {

    /** Returns true only when text was written; a cancelled preview returns false. */
    fun write(
        project: Project,
        target: CommitMessageTarget,
        text: String,
        allowAppend: Boolean = true,
    ): Boolean {
        if (text.isBlank()) return false
        val current = target.getText()
        if (current.isBlank()) {
            target.setText(text)
            return true
        }
        val dialog = PreviewDialog(project, current, text, allowAppend)
        if (!dialog.showAndGet()) return false
        val merged = merge(current, text, dialog.choice) ?: return false
        target.setText(merged)
        return true
    }

    /**
     * Pure merge behind the preview dialog. Returns null when the user cancelled, so the
     * caller leaves the existing message untouched — existing text is never lost silently.
     */
    internal fun merge(current: String, generated: String, choice: PreviewDialog.Choice): String? =
        when (choice) {
            PreviewDialog.Choice.REPLACE -> generated
            PreviewDialog.Choice.APPEND -> current.trimEnd() + "\n\n" + generated.trim() + "\n"
            PreviewDialog.Choice.NONE -> null
        }
}

/** Shared flow: collect the checked changes, generate in the background, then write. */
object CommitHelperFlow {

    private val LOG = Logger.getInstance(CommitHelperFlow::class.java)

    fun organize(
        project: Project,
        context: CommitContext,
        useLlm: Boolean = true,
        extra: ExtraContext? = null,
    ) {
        runGeneration(project, context, CommitHelperBundle.message("task.generatingCommitMessage"), allowAppend = true) {
            CommitHelperService(project).organize(context, it, useLlm, extra)
        }
    }

    /** LLM-only reformat of the existing message. The result replaces the text after confirmation. */
    fun format(project: Project, context: CommitContext) {
        runGeneration(project, context, CommitHelperBundle.message("task.formattingCommitMessage"), allowAppend = false) {
            CommitHelperService(project).format(context, it)
        }
    }

    /**
     * Ask for extra context, then run the normal generation with it attached.
     *
     * Issue detection runs git commands ([GitOps]), which must never happen on the EDT: git4idea's
     * authentication handler waits for the IDE built-in server and the platform asserts
     * "Should not wait for built-in server on EDT" (reported as an IDE internal error, 0.2.0).
     */
    fun generateWithContext(project: Project, context: CommitContext) {
        object : Task.Backgroundable(project, CommitHelperBundle.message("task.preparingContext"), true) {
            override fun run(indicator: ProgressIndicator) {
                val detectedIssue = try {
                    detectIssue(project, context)
                } catch (_: Exception) {
                    null
                }
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val dialog = ExtraContextDialog(
                        project = project,
                        detectedIssue = detectedIssue,
                        prefillNote = "",
                    )
                    if (!dialog.showAndGet()) return@invokeLater
                    organize(project, context, useLlm = true, extra = dialog.result())
                }
            }
        }.queue()
    }

    private fun runGeneration(
        project: Project,
        context: CommitContext,
        title: String,
        allowAppend: Boolean,
        generation: (ProgressIndicator) -> GenerationOutcome,
    ) {
        val app = ApplicationManager.getApplication()
        // setLoading flips Swing state (disabled editor, spinner), so it must run on the EDT.
        if (app.isDispatchThread) {
            context.target.setLoading(true)
        } else {
            app.invokeLater { context.target.setLoading(true) }
        }
        object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                var canceled = false
                val outcome = try {
                    generation(indicator)
                } catch (_: ProcessCanceledException) {
                    canceled = true
                    LOG.info("Commit Helper: generation was canceled")
                    null
                } catch (e: Exception) {
                    LOG.warn("Commit Helper: generation threw: " + e.javaClass.simpleName + ": " + e.message)
                    GenerationOutcome(
                        text = "",
                        usedFallback = true,
                        errorMessage = e.message ?: e.javaClass.simpleName,
                    )
                }
                // One EDT callback: stop the spinner, write the text and resize in a deterministic order.
                app.invokeLater {
                    try {
                        context.target.setLoading(false)
                    } catch (e: Exception) {
                        LOG.warn("Commit Helper: could not stop the loading state", e)
                    }
                    try {
                        outcome?.let { applyOutcome(project, context, it, allowAppend) }
                        if (canceled && !project.isDisposed) {
                            Notifier.info(project, CommitHelperBundle.message("notification.generationCanceled"))
                        }
                    } catch (e: Exception) {
                        LOG.warn("Commit Helper: could not apply the generation outcome", e)
                        if (!project.isDisposed) {
                            Notifier.error(
                                project,
                                CommitHelperBundle.message("notification.applyFailed", e.message ?: e.javaClass.simpleName),
                            )
                        }
                    }
                }
            }
        }.queue()
    }

    fun generateChangelog(project: Project, context: CommitContext) {
        object : Task.Backgroundable(project, CommitHelperBundle.message("task.generatingChangelog"), true) {
            override fun run(indicator: ProgressIndicator) {
                val outcome = CommitHelperService(project).generateChangelog(context, indicator)
                ApplicationManager.getApplication().invokeLater {
                    ChangelogDialog(
                        project = project,
                        commitMessage = context.target.getText(),
                        changelog = outcome.changelog,
                        prDescription = outcome.prDescription,
                    ).show()
                }
            }
        }.queue()
    }

    /**
     * Why a generation with no visible text still needs a message: blank text used to return
     * silently after the confirmation dialog (reported 2026-11-04). Internal for the regression
     * test in CommitMessageWriteTest.
     */
    internal fun blankResultMessage(outcome: GenerationOutcome): String? =
        if (outcome.text.isNotBlank()) {
            null
        } else {
            outcome.errorMessage ?: CommitHelperBundle.message("notification.emptyResult")
        }

    private fun applyOutcome(
        project: Project,
        context: CommitContext,
        outcome: GenerationOutcome,
        allowAppend: Boolean,
    ) {
        val blankMessage = blankResultMessage(outcome)
        if (blankMessage != null) {
            LOG.warn("Commit Helper: generation produced no visible text: " + blankMessage)
            Notifier.warn(project, blankMessage)
            return
        }
        val lint = try {
            CommitlintGate.lint(project, context, outcome.text)
        } catch (e: Exception) {
            LOG.warn("Commit Helper: commitlint validation failed", e)
            null
        }
        if (lint != null && CommitHelperSettings.getInstance().state.blockOnValidationErrors && lint.hasErrors) {
            Notifier.warn(
                project,
                CommitHelperBundle.message("commitlint.blocked", lint.errors.size, CommitlintGate.describe(lint)),
                retry = { organize(project, context, useLlm = true) },
            )
            return
        }
        try {
            CommitMessageWriter.write(project, context.target, outcome.text, allowAppend)
        } catch (e: Exception) {
            LOG.warn("Commit Helper: could not write the generated message", e)
            Notifier.error(
                project,
                CommitHelperBundle.message("notification.writeFailed", e.message ?: e.javaClass.simpleName),
            )
            return
        }
        CommitBoxSizing.afterWrite(context.messageComponent)

        val lintDetail = if (lint != null && (lint.hasProblems || lint.config.warning != null)) {
            "\n\n" + CommitlintGate.describe(lint)
        } else {
            ""
        }
        val detail = outcome.warning?.let { "\n\n" + it }.orEmpty() + lintDetail
        when {
            outcome.usedFallback && outcome.errorMessage != null -> Notifier.warn(
                project,
                CommitHelperBundle.message("notification.modelCallFailed", outcome.errorMessage.orEmpty()) + detail,
                retry = { organize(project, context, useLlm = true) },
            )
            outcome.usedFallback -> Notifier.info(
                project,
                CommitHelperBundle.message("notification.localFallbackInserted", outcome.providerLabel) + detail,
            )
            outcome.warning != null || lint?.hasProblems == true -> Notifier.warn(
                project,
                CommitHelperBundle.message("notification.generated", outcome.providerLabel) + detail,
            )
            else -> Notifier.info(
                project,
                if (outcome.sampled) {
                    CommitHelperBundle.message(
                        "notification.generatedSampled",
                        outcome.providerLabel,
                        outcome.includedFiles,
                    )
                } else {
                    CommitHelperBundle.message("notification.generated", outcome.providerLabel)
                },
            )
        }
    }

    private fun detectIssue(project: Project, context: CommitContext): String? {
        val gitOps = GitOps.forPath(project, firstChangeRoot(project, context)) ?: return null
        return IssueKeyExtractor.extract(gitOps.branchName(), gitOps.recentSubjects(5))
    }

    private fun firstChangeRoot(project: Project, context: CommitContext): File? {
        val change = context.includedChanges.firstOrNull() ?: return null
        val file = (change.afterRevision?.file ?: change.beforeRevision?.file)?.ioFile ?: return null
        return GitRootLocator.findRoot(file.parentFile)
    }
}

/** Shared visibility switch used by all commit-panel actions. */
object CommitActionVisibility {

    fun apply(e: AnActionEvent, visible: Boolean, textKey: String, descriptionKey: String) {
        e.presentation.isVisible = visible
        e.presentation.isEnabled = e.project != null
        localize(e, textKey, descriptionKey)
        // The action update is a reliable moment to install live commitlint validation for
        // the commit message box (the editor may predate CommitMessage's document user data).
        CommitMessageLintRegistry.attachFromDataContext(e.dataContext)
    }

    /** Localized label/tooltip; the plugin.xml attributes remain the English fallback. */
    fun localize(e: AnActionEvent, textKey: String, descriptionKey: String) {
        e.presentation.text = CommitHelperBundle.message(textKey)
        e.presentation.description = CommitHelperBundle.message(descriptionKey)
    }
}

/** Entry point in the commit message toolbar (Vcs.MessageActionGroup). */
class OrganizeCommitMessageAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val settings = CommitHelperSettings.getInstance()
        CommitActionVisibility.apply(
            e,
            settings.state.showGenerateAction,
            "action.generate.text",
            "action.generate.description",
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
        CommitHelperFlow.organize(project, context)
    }
}

/** Generate with extra context (issue links, notes, Skip CI). Visible by default. */
class GenerateWithContextAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val settings = CommitHelperSettings.getInstance()
        CommitActionVisibility.apply(
            e,
            settings.state.showContextAction,
            "action.context.text",
            "action.context.description",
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
        CommitHelperFlow.generateWithContext(project, context)
    }
}

/** Reformat the existing message with the selected template. Hidden by default. */
class FormatCommitMessageAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val settings = CommitHelperSettings.getInstance()
        CommitActionVisibility.apply(
            e,
            settings.state.showFormatAction,
            "action.format.text",
            "action.format.description",
        )
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        OnboardingNotifier.onActionStarted(project)
        val context = CommitContextAdapter.read(project, e.dataContext)
        if (context.readFailure != null) {
            Notifier.warn(project, context.readFailure)
            return
        }
        CommitHelperFlow.format(project, context)
    }
}

/** M3 entry point: changelog + PR description preview (copy only). */
class GenerateChangelogAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
        CommitActionVisibility.localize(e, "action.changelog.text", "action.changelog.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        OnboardingNotifier.onActionStarted(project)
        val context = CommitContextAdapter.read(project, e.dataContext)
        if (context.isEmpty) {
            Notifier.warn(project, context.readFailure ?: CommitHelperBundle.message("error.noChangesChecked"))
            return
        }
        CommitHelperFlow.generateChangelog(project, context)
    }
}

/** Kept for future use by tests that need the outcome shape without a dialog. */
internal fun ChangelogOutcome.isUsable(): Boolean = changelog.isNotBlank()
