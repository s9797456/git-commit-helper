package com.caye.commithelper.ui

import com.caye.commithelper.commitlint.CommitMessageLinter
import com.caye.commithelper.commitlint.CommitlintConfig
import com.caye.commithelper.commitlint.CommitlintRule
import com.caye.commithelper.compose.ComposeFields
import com.caye.commithelper.compose.ComposeMessageBuilder
import com.caye.commithelper.compose.ComposeSuggestions
import com.caye.commithelper.i18n.CommitHelperBundle
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Compose Commit Message: type -> suggested scope -> subject, then optional body, a breaking
 * change checkbox with description, and an issue reference. Shows live commitlint feedback and
 * only ever returns the built text; writing it into the commit box is the caller's job.
 */
class ComposeCommitMessageDialog(
    private val project: Project,
    typeOptions: List<String>,
    private val scopeCandidates: ComposeSuggestions.ScopeCandidates,
    issuePrefill: String,
    private val config: CommitlintConfig,
    private val blockOnErrors: Boolean,
) : DialogWrapper(project) {

    private val typeBox = JComboBox<String>().apply {
        isEditable = true
        model = DefaultComboBoxModel(typeOptions.toTypedArray())
        selectedItem = typeOptions.firstOrNull().orEmpty()
    }
    private val scopeBox = JComboBox<String>()
    private val subjectField = JTextField(48)
    private val bodyArea = JBTextArea(5, 48).apply { lineWrap = true; wrapStyleWord = true }
    private val breakingCheck = JCheckBox(CommitHelperBundle.message("dialog.compose.breaking"))
    private val breakingField = JTextField(40)
    private val issueField = JTextField(24).apply { text = issuePrefill }
    private val previewArea = JBTextArea(6, 48)
    private val validationLabel = JBLabel(" ")
    private val fixButton = JButton(CommitHelperBundle.message("dialog.compose.fix"))

    init {
        title = CommitHelperBundle.message("dialog.compose.title")
        isResizable = true
        val scopeValues = ArrayList<String>()
        scopeValues.add("")
        scopeValues.addAll(scopeCandidates.values)
        scopeBox.model = DefaultComboBoxModel(scopeValues.toTypedArray())
        scopeBox.isEditable = !scopeCandidates.restricted
        previewArea.isEditable = false
        previewArea.lineWrap = true
        previewArea.wrapStyleWord = true
        init()
        wireListeners()
        updatePreview()
    }

    private fun wireListeners() {
        val listener = object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = updatePreview()
            override fun removeUpdate(e: DocumentEvent) = updatePreview()
            override fun changedUpdate(e: DocumentEvent) = updatePreview()
        }
        subjectField.document.addDocumentListener(listener)
        bodyArea.document.addDocumentListener(listener)
        breakingField.document.addDocumentListener(listener)
        issueField.document.addDocumentListener(listener)
        typeBox.addActionListener { updatePreview() }
        scopeBox.addActionListener { updatePreview() }
        breakingCheck.addActionListener { updatePreview() }
        fixButton.addActionListener { applyMechanicalFix() }
    }

    override fun createCenterPanel(): JComponent {
        val form = JPanel(GridBagLayout())
        var row = 0

        fun addRow(label: String, component: JComponent) {
            val left = GridBagConstraints()
            left.gridx = 0
            left.gridy = row
            left.anchor = GridBagConstraints.NORTHWEST
            left.insets = Insets(JBUI.scale(4), 0, JBUI.scale(4), JBUI.scale(8))
            form.add(JBLabel(label), left)
            val right = GridBagConstraints()
            right.gridx = 1
            right.gridy = row
            right.weightx = 1.0
            right.fill = GridBagConstraints.HORIZONTAL
            right.insets = Insets(JBUI.scale(4), 0, JBUI.scale(4), 0)
            form.add(component, right)
            row++
        }

        addRow(CommitHelperBundle.message("dialog.compose.type"), typeBox)
        addRow(CommitHelperBundle.message("dialog.compose.scope"), scopeBox)
        addRow(CommitHelperBundle.message("dialog.compose.subject"), subjectField)
        addRow(CommitHelperBundle.message("dialog.compose.body"), JBScrollPane(bodyArea))
        addRow("", breakingCheck)
        addRow(CommitHelperBundle.message("dialog.compose.breakingDescription"), breakingField)
        addRow(CommitHelperBundle.message("dialog.compose.issue"), issueField)
        addRow(CommitHelperBundle.message("dialog.compose.preview"), JBScrollPane(previewArea))

        val validationConstraints = GridBagConstraints()
        validationConstraints.gridx = 0
        validationConstraints.gridy = row
        validationConstraints.gridwidth = 2
        validationConstraints.weightx = 1.0
        validationConstraints.fill = GridBagConstraints.HORIZONTAL
        validationConstraints.anchor = GridBagConstraints.WEST
        validationConstraints.insets = Insets(JBUI.scale(8), 0, 0, 0)
        form.add(validationLabel, validationConstraints)
        row++

        val buttonConstraints = GridBagConstraints()
        buttonConstraints.gridx = 0
        buttonConstraints.gridy = row
        buttonConstraints.gridwidth = 2
        buttonConstraints.anchor = GridBagConstraints.WEST
        buttonConstraints.insets = Insets(JBUI.scale(6), 0, 0, 0)
        form.add(fixButton, buttonConstraints)

        val hint = if (scopeCandidates.restricted) {
            CommitHelperBundle.message("dialog.compose.scopeRestricted")
        } else {
            CommitHelperBundle.message("dialog.compose.scopeHint")
        }
        val root = JPanel(BorderLayout(0, JBUI.scale(4)))
        root.add(form, BorderLayout.CENTER)
        root.add(JBLabel(hint), BorderLayout.SOUTH)
        root.preferredSize = Dimension(JBUI.scale(640), JBUI.scale(620))
        return root
    }

    private fun comboText(box: JComboBox<String>): String {
        if (box.isEditable) {
            val item = box.editor?.item?.toString()
            if (item != null) return item.trim()
        }
        return (box.selectedItem as? String).orEmpty().trim()
    }

    fun fields(): ComposeFields = ComposeFields(
        type = comboText(typeBox),
        scope = comboText(scopeBox),
        subject = subjectField.text.trim(),
        body = bodyArea.text.trim(),
        breaking = breakingCheck.isSelected,
        breakingDescription = breakingField.text.trim(),
        issue = issueField.text.trim(),
    )

    fun message(): String = ComposeMessageBuilder.build(fields())

    private fun updatePreview() {
        val fields = fields()
        val message = ComposeMessageBuilder.build(fields)
        previewArea.text = message
        breakingField.isEnabled = fields.breaking

        val result = CommitMessageLinter.lint(message, config)
        val lines = ArrayList<String>()
        result.config.warning?.takeIf { it.isNotBlank() }?.let { lines.add(it) }
        lines.addAll(ComposeMessageBuilder.warnings(fields))
        for (problem in result.problems) {
            val prefix = if (problem.severity >= 2) "ERROR" else "WARN"
            lines.add(prefix + ": " + problem.message)
        }
        if (lines.isEmpty()) lines.add(CommitHelperBundle.message("dialog.compose.noProblems"))
        validationLabel.text = "<html>" + lines.joinToString("<br>") { escapeHtml(it) } + "</html>"
        if (blockOnErrors && result.hasErrors) {
            validationLabel.text = validationLabel.text + "<br>" +
                escapeHtml(CommitHelperBundle.message("dialog.compose.blocked"))
        }
        fixButton.isEnabled = CommitMessageLinter.canFixMechanically(message, config)
        isOKActionEnabled = !(blockOnErrors && result.hasErrors)
    }

    /** One click, mechanical fixes only: trim whitespace and a trailing subject period. */
    private fun applyMechanicalFix() {
        var type = comboText(typeBox)
        var scope = comboText(scopeBox)
        var subject = subjectField.text.trim()
        val fullStop: CommitlintRule? = config.rules["subject-full-stop"]
        if (fullStop != null && fullStop.level > 0 && fullStop.condition == "never") {
            val suffix = fullStop.stringValue(".")
            if (suffix.isNotEmpty() && subject.endsWith(suffix)) {
                subject = subject.removeSuffix(suffix).trimEnd()
            }
        }
        type = type.trim()
        scope = scope.trim()
        typeBox.selectedItem = type
        if (scopeBox.isEditable) scopeBox.selectedItem = scope else {
            val model = scopeBox.model
            val index = if (model is DefaultComboBoxModel<*>) model.getIndexOf(scope) else -1
            if (index >= 0) scopeBox.selectedIndex = index
        }
        subjectField.text = subject
        bodyArea.text = bodyArea.text.lines().joinToString("\n") { it.trimEnd() }.trim()
        breakingField.text = breakingField.text.trim()
        issueField.text = issueField.text.trim()
        updatePreview()
    }

    override fun doOKAction() {
        val result = CommitMessageLinter.lint(message(), config)
        if (blockOnErrors && result.hasErrors) {
            updatePreview()
            return
        }
        super.doOKAction()
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
