package com.caye.commithelper.action

import com.caye.commithelper.commitlint.CommitMessageLinter
import com.caye.commithelper.commitlint.CommitlintGate
import com.caye.commithelper.settings.CommitHelperSettings
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.vcs.ui.CommitMessage

/** One-click mechanical fixes for the commit message box: trim whitespace and trailing period. */
class FixCommitMessageLintAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val isCommitMessage = editor?.document?.getUserData(CommitMessage.DATA_KEY) != null
        val fixable = isCommitMessage && canFix(e)
        e.presentation.isEnabled = fixable
        e.presentation.isVisible = isCommitMessage
        if (isCommitMessage) {
            CommitActionVisibility.localize(e, "action.fixLint.text", "action.fixLint.description")
        }
    }

    private fun canFix(e: AnActionEvent): Boolean {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return false
        val project = e.project ?: return false
        return try {
            val root = CommitlintGate.rootFor(project, null)
            val config = CommitlintGate.configFor(root)
            CommitMessageLinter.canFixMechanically(editor.document.text, config)
        } catch (_: Exception) {
            false
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val project = e.project ?: return
        if (editor.document.getUserData(CommitMessage.DATA_KEY) == null) return
        val root = CommitlintGate.rootFor(project, null)
        val config = CommitlintGate.configFor(root)
        val document = editor.document
        val fixed = CommitMessageLinter.applyMechanicalFixes(document.text, config)
        if (fixed == document.text) return
        WriteCommandAction.runWriteCommandAction(project) {
            if (document.text == fixed) return@runWriteCommandAction
            document.setText(fixed)
        }
    }
}
