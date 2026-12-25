package com.caye.commithelper.ui

import com.caye.commithelper.flow.ReleaseFlowPrompts
import com.caye.commithelper.flow.ReleaseOptions
import com.caye.commithelper.flow.ReleasePreparation
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextField

/** Confirmation/edit surface for the explicit 0.2.3 commit / push / tag flow. */
class ReleaseFlowDialog(
    project: Project,
    private val prep: ReleasePreparation,
    private val currentBranch: String,
    private val stagedOnly: Boolean,
) : DialogWrapper(project) {

    private val branchField = JTextField(prep.branchSuggestion, 40)
    private val messageArea = JBTextArea(prep.commitMessage, 8, 50).apply { lineWrap = true; wrapStyleWord = true }
    private val commitCheck = JCheckBox("commit", true)
    private val pushCheck = JCheckBox("push", false)
    private val tagCheck = JCheckBox("tag", false)
    private val tagField = JTextField(prep.tagSuggestion?.tagName.orEmpty(), 32)
    private val tagMessageArea = JBTextArea(prep.tagSuggestion?.tagMessage.orEmpty(), 4, 50).apply {
        lineWrap = true; wrapStyleWord = true
    }
    private val mergeBox = JComboBox(arrayOf("(do not merge)") + prep.localBranches.toTypedArray())

    init {
        title = "Commit Helper: commit / push / tag"
        isResizable = true
        init()
        setOKButtonText("Execute")
        updateEnabled()
        commitCheck.addActionListener { updateEnabled() }
        pushCheck.addActionListener { updateEnabled() }
        tagCheck.addActionListener { updateEnabled() }
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(GridBagLayout())
        var row = 0
        fun add(label: String, component: JComponent) {
            val c = GridBagConstraints()
            c.gridx = 0; c.gridy = row; c.anchor = GridBagConstraints.NORTHWEST
            c.insets = Insets(JBUI.scale(4), 0, JBUI.scale(4), JBUI.scale(8))
            panel.add(JBLabel(label), c)
            val v = GridBagConstraints()
            v.gridx = 1; v.gridy = row; v.weightx = 1.0; v.fill = GridBagConstraints.HORIZONTAL
            v.insets = Insets(JBUI.scale(4), 0, JBUI.scale(4), 0)
            panel.add(component, v)
            row++
        }
        add("Current branch", JBLabel(currentBranch.ifBlank { "(detached)" }))
        add("New branch (LLM)", branchField)
        add("Commit message", JBScrollPane(messageArea))
        add("Steps", JPanel().apply {
            layout = BorderLayout()
            add(JPanel().apply {
                layout = BorderLayout()
                add(commitCheck, BorderLayout.WEST)
                add(pushCheck, BorderLayout.CENTER)
                add(tagCheck, BorderLayout.EAST)
            }, BorderLayout.WEST)
        })
        add("Tag name", tagField)
        add("Tag message", JBScrollPane(tagMessageArea))
        add("Merge target (tag + push)", mergeBox)
        add("Remote", JBLabel(prep.remote.ifBlank { "(no remote configured)" }))
        if (stagedOnly) add("Input", JBLabel("staged-only"))
        if (prep.warnings.isNotEmpty()) {
            val warning = prep.warnings.joinToString("<br>") { it.replace("<", "&lt;").replace(">", "&gt;") }
            add("Warnings", JBLabel("<html>" + warning + "</html>"))
        }
        val root = JPanel(BorderLayout())
        root.add(panel, BorderLayout.CENTER)
        root.preferredSize = Dimension(JBUI.scale(720), JBUI.scale(560))
        return root
    }

    private fun updateEnabled() {
        val tag = tagCheck.isSelected
        val push = pushCheck.isSelected
        tagField.isEnabled = tag
        tagMessageArea.isEnabled = tag
        mergeBox.isEnabled = tag && push
    }

    override fun doValidate(): ValidationInfo? {
        val branch = branchField.text.trim()
        if (branch.isEmpty()) return ValidationInfo("Branch name is required.", branchField)
        if (!ReleaseFlowPrompts.isValidBranchName(branch)) return ValidationInfo("Invalid Git branch name.", branchField)
        if (prep.localBranches.contains(branch)) return ValidationInfo("Branch already exists.", branchField)
        if (commitCheck.isSelected && messageArea.text.isBlank()) return ValidationInfo("Commit message is required.", messageArea)
        if (!commitCheck.isSelected && !pushCheck.isSelected && !tagCheck.isSelected) return ValidationInfo("Select at least one of commit / push / tag.")
        if (tagCheck.isSelected) {
            val tag = tagField.text.trim()
            if (tag.isEmpty() || !ReleaseFlowPrompts.isValidTagName(tag)) return ValidationInfo("Tag name is invalid.", tagField)
            if (prep.existingTags.contains(tag)) return ValidationInfo("Tag already exists.", tagField)
            if (tagMessageArea.text.isBlank()) return ValidationInfo("Tag message is required.", tagMessageArea)
            val target = mergeBox.selectedItem as? String
            if (target != null && target != "(do not merge)") {
                if (!pushCheck.isSelected) return ValidationInfo("Choose push to enable merge target.")
                if (!prep.localBranches.contains(target)) return ValidationInfo("Merge target branch does not exist.", mergeBox)
            }
        }
        return null
    }

    fun options(): ReleaseOptions {
        val target = if (tagCheck.isSelected && pushCheck.isSelected) {
            (mergeBox.selectedItem as? String)?.takeIf { it != "(do not merge)" }
        } else null
        return ReleaseOptions(
            branchName = branchField.text.trim(),
            commitMessage = messageArea.text.trim(),
            tagName = tagField.text.trim(),
            tagMessage = tagMessageArea.text.trim(),
            commit = commitCheck.isSelected,
            push = pushCheck.isSelected,
            tag = tagCheck.isSelected,
            mergeTarget = target,
            remote = prep.remote,
        )
    }
}
