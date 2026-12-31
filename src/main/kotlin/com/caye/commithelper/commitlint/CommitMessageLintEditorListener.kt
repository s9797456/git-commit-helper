package com.caye.commithelper.commitlint

import com.caye.commithelper.collect.GitRootLocator
import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.settings.CommitHelperSettings
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.ui.CommitMessage
import java.io.File
import java.util.WeakHashMap
import javax.swing.Icon

/**
 * Live commitlint feedback for manual edits in the commit message box: any editor whose
 * document is a CommitMessage document gets a wave-underlined header, an error-stripe tooltip
 * and a gutter icon while there are problems. The validation runs as the text changes.
 */
class CommitMessageLintEditorListener : EditorFactoryListener {

    override fun editorCreated(event: EditorFactoryEvent) {
        CommitMessageLintRegistry.attach(event.editor)
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        CommitMessageLintRegistry.detach(event.editor)
    }
}

/** Keeps one tracker per commit-message editor. Also reachable from action updates so the
 * hook works when the editor was created before CommitMessage put its DATA_KEY on the document. */
object CommitMessageLintRegistry {
    private val trackers = WeakHashMap<Editor, CommitMessageLintTracker>()

    fun attach(editor: Editor) {
        if (editor.document.getUserData(CommitMessage.DATA_KEY) == null) return
        if (trackers.containsKey(editor)) return
        val tracker = CommitMessageLintTracker(editor)
        trackers[editor] = tracker
        tracker.attach()
    }

    fun detach(editor: Editor) {
        trackers.remove(editor)?.dispose()
    }

    /** Called from the commit toolbar action updates: installs the tracker from the data context. */
    fun attachFromDataContext(context: DataContext) {
        try {
            val document = context.getData(VcsDataKeys.COMMIT_MESSAGE_DOCUMENT) ?: return
            val project = context.getData(CommonDataKeys.PROJECT)
            for (editor in EditorFactory.getInstance().getEditors(document, project)) attach(editor)
        } catch (_: Exception) {
            // Validation is advisory: never let this break the action update.
        }
    }
}

/** One document listener per commit message editor. */
internal class CommitMessageLintTracker(private val editor: Editor) : DocumentListener {

    private val highlighters = ArrayList<RangeHighlighter>()
    private var attached = false

    fun attach() {
        if (attached) return
        attached = true
        editor.document.addDocumentListener(this)
        refresh()
    }

    fun dispose() {
        if (!attached) return
        attached = false
        editor.document.removeDocumentListener(this)
        clearHighlighters()
    }

    override fun documentChanged(event: DocumentEvent) {
        refresh()
    }

    private fun refresh() {
        val text = editor.document.text
        if (text.isBlank()) {
            clearHighlighters()
            return
        }
        val config = try {
            val project: Project? = editor.project
            val base = project?.basePath?.let { File(it) }
            val root = GitRootLocator.findRoot(base) ?: base
            CommitlintConfigLoader.load(root, CommitHelperSettings.getInstance().state.commitTypes)
        } catch (_: Exception) {
            return
        }
        val result = CommitMessageLinter.lint(text, config)
        showProblems(result)
    }

    private fun showProblems(result: LintResult) {
        clearHighlighters()
        if (!result.hasProblems) return
        val document = editor.document
        val text = document.text
        val breakIndex = text.indexOf('\n')
        val end = if (breakIndex < 0) text.length else breakIndex
        if (end <= 0) return

        val isError = result.hasErrors
        val color = if (isError) java.awt.Color(220, 60, 60) else java.awt.Color(210, 140, 20)
        val attributes = TextAttributes().apply {
            effectType = EffectType.WAVE_UNDERSCORE
            effectColor = color
            errorStripeColor = color
        }
        val summary = buildString {
            append(CommitHelperBundle.message("commitlint.summary", result.errors.size, result.warnings.size))
            append("\n")
            append(result.summary())
        }
        val highlighter = try {
            editor.markupModel.addRangeHighlighter(
                0,
                end,
                HighlighterLayer.WARNING,
                attributes,
                HighlighterTargetArea.EXACT_RANGE,
            )
        } catch (_: Exception) {
            null
        } ?: return
        highlighter.errorStripeTooltip = summary
        highlighter.setGutterIconRenderer(LintGutterIconRenderer(summary, isError))
        highlighters.add(highlighter)
    }

    private fun clearHighlighters() {
        if (highlighters.isEmpty()) return
        val model = editor.markupModel
        for (highlighter in highlighters) {
            try {
                model.removeHighlighter(highlighter)
            } catch (_: Exception) {
            }
        }
        highlighters.clear()
    }

    private class LintGutterIconRenderer(
        private val tooltip: String,
        private val error: Boolean,
    ) : GutterIconRenderer() {
        override fun getIcon(): Icon = if (error) AllIcons.General.Error else AllIcons.General.Warning
        override fun getTooltipText(): String = tooltip
        override fun isNavigateAction(): Boolean = false
        override fun equals(other: Any?): Boolean = other is LintGutterIconRenderer && other.tooltip == tooltip
        override fun hashCode(): Int = tooltip.hashCode()
    }
}
