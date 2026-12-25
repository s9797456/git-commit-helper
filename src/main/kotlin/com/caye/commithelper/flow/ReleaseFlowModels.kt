package com.caye.commithelper.flow

import com.google.gson.JsonParser

data class TagSuggestion(val tagName: String, val tagMessage: String = "")

data class ReleaseOptions(
    val branchName: String,
    val commitMessage: String,
    val tagName: String = "",
    val tagMessage: String = "",
    val commit: Boolean,
    val push: Boolean,
    val tag: Boolean,
    val mergeTarget: String? = null,
    val remote: String = "",
)

data class ReleaseResult(
    val success: Boolean,
    val completed: List<String>,
    val error: String? = null,
)

object ReleaseFlowPrompts {

    fun branchPrompt(
        commitMessage: String,
        diffText: String,
        examples: List<String>,
        branches: List<String>,
    ): String = buildString {
        appendLine("You are naming the Git branch for the current change set.")
        appendLine("The user supplied these branch-name examples. Follow their naming style freely; do not enforce SemVer or a fixed prefix:")
        examples.filter { it.isNotBlank() }.forEach { appendLine("- " + it) }
        appendLine()
        appendLine("Recent local branches (for context, do not copy blindly):")
        branches.take(60).forEach { appendLine("- " + it) }
        appendLine()
        appendLine("Commit message:")
        appendLine(commitMessage.take(4000))
        appendLine()
        appendLine("Code change diff:")
        appendLine(diffText.take(12000))
        appendLine()
        appendLine("Return STRICT JSON only, with no Markdown:")
        appendLine("{\"branchName\":\"...\",\"reason\":\"...\"}")
        appendLine("branchName must be a valid Git branch name, unique among the listed branches, and must not be blank.")
    }

    fun tagPrompt(
        commitMessage: String,
        diffText: String,
        branchName: String,
        tagRules: String,
        existingTags: List<String>,
    ): String = buildString {
        appendLine("You are creating an annotated Git tag name and its tag message.")
        appendLine("User supplied tag examples/rules (verbatim — infer freely from them, do not apply a fixed formula):")
        appendLine(tagRules.take(4000))
        appendLine()
        appendLine("Existing tags (avoid duplicates):")
        existingTags.take(80).forEach { appendLine("- " + it) }
        appendLine()
        appendLine("Branch: " + branchName)
        appendLine("Commit message:")
        appendLine(commitMessage.take(4000))
        appendLine()
        appendLine("Code change diff:")
        appendLine(diffText.take(12000))
        appendLine()
        appendLine("Return STRICT JSON only, with no Markdown:")
        appendLine("{\"tagName\":\"...\",\"tagMessage\":\"...\"}")
        appendLine("tagName must be a valid Git tag name and unique among existing tags. tagMessage is the annotated tag message.")
    }

    fun parseBranchName(raw: String): String? {
        val obj = parseObject(raw)
        val fromJson = obj?.get("branchName")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("branch")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
        val value = fromJson ?: firstNonEmptyLine(raw)?.let(::unwrap)
        return value?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun parseTagSuggestion(raw: String): TagSuggestion? {
        val obj = parseObject(raw)
        val name = obj?.get("tagName")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("tag")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString
            ?: firstNonEmptyLine(raw)?.let(::unwrap)
        if (name.isNullOrBlank()) return null
        val message = obj?.get("tagMessage")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj?.get("description")?.takeIf { it.isJsonPrimitive }?.asString
            ?: ""
        return TagSuggestion(name.trim(), message.trim())
    }

    fun isValidBranchName(name: String): Boolean = validRef(name, branch = true)

    fun isValidTagName(name: String): Boolean = validRef(name, branch = false)

    private fun validRef(name: String, branch: Boolean): Boolean {
        val value = name.trim()
        if (value.isEmpty() || value.length > 240) return false
        if (value.startsWith("-") || value.endsWith("/") || value.startsWith("/") || value.endsWith(".")) return false
        if (value.contains("..") || value.contains("//") || value.contains("@{") || value.contains("\\")) return false
        if (value.endsWith(".lock")) return false
        if (value.any { it.code <= 32 || it == '~' || it == '^' || it == ':' || it == '?' || it == '*' || it == '[' || it == ']' }) return false
        if (branch && value == "@") return false
        return value.isNotBlank()
    }

    private fun parseObject(raw: String): com.google.gson.JsonObject? {
        val text = strip(raw)
        val candidates = listOf(text, stripFences(text), extractObject(text))
        for (candidate in candidates) {
            if (candidate.isNullOrBlank()) continue
            try {
                val root = JsonParser.parseString(candidate)
                if (root.isJsonObject) return root.asJsonObject
            } catch (_: Exception) { }
        }
        return null
    }

    private fun strip(raw: String): String = raw.trim()
    private fun stripFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val body = trimmed.removePrefix("```").substringAfter('\n', "")
        val end = body.lastIndexOf("```")
        return (if (end >= 0) body.substring(0, end) else body).trim()
    }
    private fun extractObject(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        return if (start >= 0 && end > start) raw.substring(start, end + 1) else null
    }
    private fun firstNonEmptyLine(raw: String): String? = stripFences(raw).lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }
    private fun unwrap(value: String): String = value.trim().trim('"').trim('\'').trim().removePrefix("`").removeSuffix("`").trim()
}
