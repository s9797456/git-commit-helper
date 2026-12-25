package com.caye.commithelper.action

import com.caye.commithelper.adapter.CommitContextAdapter
import com.caye.commithelper.flow.GitFlowGit
import com.caye.commithelper.flow.ReleaseFlowService
import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.notify.Notifier
import com.caye.commithelper.notify.OnboardingNotifier
import com.caye.commithelper.settings.CommitHelperSettings
import com.caye.commithelper.ui.ReleaseFlowDialog
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task

/** Explicit 0.2.3 flow: LLM branch/tag suggestions, then commit / push / annotated tag. */
class ReleaseFlowAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val state = CommitHelperSettings.getInstance().state
        e.presentation.isVisible = state.showReleaseAction
        e.presentation.isEnabled = e.project != null
        e.presentation.text = CommitHelperBundle.message("action.release.text")
        e.presentation.description = CommitHelperBundle.message("action.release.description")
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        OnboardingNotifier.onActionStarted(project)
        val context = CommitContextAdapter.read(project, e.dataContext)
        val state = CommitHelperSettings.getInstance().state
        if (context.isEmpty && !state.stagedOnly) {
            Notifier.warn(project, context.readFailure ?: CommitHelperBundle.message("error.noChangesChecked"))
            return
        }
        object : Task.Backgroundable(project, "Commit Helper: preparing release flow", true) {
            override fun run(indicator: ProgressIndicator) {
                val service = ReleaseFlowService(project)
                val prep = try {
                    service.prepare(context, indicator, context.target.getText())
                } catch (ex: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) Notifier.error(project, "Release flow could not prepare: " + (ex.message ?: ex.javaClass.simpleName))
                    }
                    return
                }
                val currentBranch = GitFlowGit(project, prep.root).currentBranch()
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val dialog = ReleaseFlowDialog(project, prep, currentBranch, state.stagedOnly)
                    if (!dialog.showAndGet()) return@invokeLater
                    val options = dialog.options()
                    object : Task.Backgroundable(project, "Commit Helper: executing release flow", true) {
                        override fun run(indicator: ProgressIndicator) {
                            val result = try {
                                service.execute(context, prep.root, options)
                            } catch (ex: Exception) {
                                com.caye.commithelper.flow.ReleaseResult(false, emptyList(), ex.message ?: ex.javaClass.simpleName)
                            }
                            ApplicationManager.getApplication().invokeLater {
                                if (project.isDisposed) return@invokeLater
                                if (result.success) {
                                    Notifier.info(project, "Commit Helper: " + result.completed.joinToString(" -> "))
                                } else {
                                    Notifier.error(project, "Release flow stopped: " + (result.error ?: "unknown error"))
                                }
                            }
                        }
                    }.queue()
                }
            }
        }.queue()
    }
}
