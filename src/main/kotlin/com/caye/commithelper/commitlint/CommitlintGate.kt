package com.caye.commithelper.commitlint

import com.caye.commithelper.adapter.CommitContext
import com.caye.commithelper.collect.GitRootLocator
import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.settings.CommitHelperSettings
import com.intellij.openapi.project.Project
import java.io.File

/** Shared lookup for the validation gate: which repo root, which config, how to describe it. */
object CommitlintGate {

    fun rootFor(project: Project, context: CommitContext?): File? {
        if (context != null) {
            for (change in context.includedChanges) {
                val file = change.afterRevision?.file ?: change.beforeRevision?.file ?: continue
                GitRootLocator.findRoot(file.ioFile.parentFile)?.let { return it }
            }
            for (file in context.unversionedFiles()) {
                GitRootLocator.findRoot(file.parentFile)?.let { return it }
            }
        }
        val base = project.basePath ?: return null
        return GitRootLocator.findRoot(File(base)) ?: File(base)
    }

    fun configFor(root: File?): CommitlintConfig =
        CommitlintConfigLoader.load(root, CommitHelperSettings.getInstance().state.commitTypes)

    fun lint(project: Project, context: CommitContext?, message: String): LintResult =
        CommitMessageLinter.lint(message, configFor(rootFor(project, context)))

    /** Human-readable block: optional config warning + problem list. Blank when nothing is wrong. */
    fun describe(result: LintResult): String {
        val parts = ArrayList<String>()
        result.config.warning?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        if (result.hasProblems) {
            parts.add(
                CommitHelperBundle.message(
                    "commitlint.summary",
                    result.errors.size,
                    result.warnings.size,
                ) + "\n" + result.summary(),
            )
        }
        return parts.joinToString("\n")
    }
}
