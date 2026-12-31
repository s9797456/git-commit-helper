package com.caye.commithelper.commitlint

import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.settings.CommitType
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File

/**
 * Reads the static commitlint configuration formats without executing JavaScript or loading
 * npm packages: .commitlintrc (JSON), .commitlintrc.json, .commitlintrc.yaml/.yml and the
 * package.json "commitlint" field. The built-in @commitlint/config-conventional preset is
 * supported inside extends; unknown extends entries are ignored and reported.
 */
object CommitlintConfigLoader {

    private val STATIC_FILES = listOf(
        ".commitlintrc", ".commitlintrc.json", ".commitlintrc.yaml", ".commitlintrc.yml",
    )

    private val JS_FILES = listOf(
        ".commitlintrc.js", ".commitlintrc.cjs", ".commitlintrc.mjs",
        ".commitlintrc.ts", ".commitlintrc.cts",
    )

    const val CONVENTIONAL = "@commitlint/config-conventional"

    val SUPPORTED_RULES: Set<String> = setOf(
        "type-enum", "scope-enum", "type-empty", "scope-empty", "subject-empty",
        "subject-full-stop", "subject-max-length", "header-max-length", "header-trim",
        "body-leading-blank", "body-max-line-length", "footer-leading-blank",
        "footer-max-line-length", "body-empty", "footer-empty",
        // The conventional preset also turns these on; mapping them keeps it faithful.
        "type-case", "subject-case",
    )

    /** Loads the repository config from [rootDir], or the built-in plugin fallback rules. */
    fun load(rootDir: File?, types: List<CommitType>): CommitlintConfig {
        if (rootDir == null) return fallback(types)
        val root = if (rootDir.isDirectory) rootDir else rootDir.parentFile ?: return fallback(types)
        for (name in STATIC_FILES) {
            val file = File(root, name)
            if (file.isFile) {
                val text = readText(file)
                    ?: return fallbackWithWarning(types, CommitHelperBundle.message("commitlint.config.invalid", name, "unreadable file"))
                return parse(text, name, types)
            }
        }
        val packageJson = File(root, "package.json")
        if (packageJson.isFile) {
            val text = readText(packageJson)
            if (text != null) {
                try {
                    val rootObject = JsonParser.parseString(text).asJsonObject
                    val commitlint = rootObject.get("commitlint")
                    if (commitlint != null && commitlint.isJsonObject) {
                        return configFromObject(commitlint.asJsonObject, "package.json#commitlint", types)
                    }
                } catch (_: Exception) {
                    // A broken package.json is not a commitlint config: keep the plugin fallback.
                }
            }
        }
        for (name in JS_FILES) {
            if (File(root, name).isFile) {
                return fallbackWithWarning(
                    types,
                    CommitHelperBundle.message("commitlint.config.unsupported", name),
                )
            }
        }
        return fallback(types)
    }

    /** Parses one config text. Never throws: malformed configs fall back with a warning. */
    fun parse(text: String, fileName: String, types: List<CommitType>): CommitlintConfig {
        val obj = try {
            when {
                fileName.endsWith(".yaml") || fileName.endsWith(".yml") -> parseYaml(text)
                fileName.endsWith(".json") -> parseJson(text)
                else -> try {
                    parseJson(text)
                } catch (_: Exception) {
                    parseYaml(text)
                }
            }
        } catch (e: Exception) {
            return fallbackWithWarning(
                types,
                CommitHelperBundle.message(
                    "commitlint.config.invalid",
                    fileName,
                    e.message ?: e.javaClass.simpleName,
                ),
            )
        }
        if (obj == null) {
            return fallbackWithWarning(
                types,
                CommitHelperBundle.message("commitlint.config.invalid", fileName, "not a mapping"),
            )
        }
        return configFromObject(obj, fileName, types)
    }

    /** Rules used when no commitlint config exists: derived from the configured commit types. */
    fun fallback(types: List<CommitType>): CommitlintConfig {
        val rules = LinkedHashMap<String, CommitlintRule>()
        val typeNames = types.map { it.type.trim() }.filter { it.isNotEmpty() }.distinct()
        if (typeNames.isNotEmpty()) {
            rules["type-enum"] = CommitlintRule("type-enum", 2, "always", typeNames)
        }
        rules["subject-empty"] = CommitlintRule("subject-empty", 2, "never")
        rules["subject-max-length"] = CommitlintRule("subject-max-length", 2, "always", listOf("72"))
        rules["subject-full-stop"] = CommitlintRule("subject-full-stop", 2, "never", listOf("."))
        rules["body-max-line-length"] = CommitlintRule("body-max-line-length", 2, "always", listOf("100"))
        return CommitlintConfig(
            rules = rules,
            source = CommitHelperBundle.message("commitlint.source.settings"),
            fromFile = false,
        )
    }

    /** The built-in @commitlint/config-conventional rule set (the parts this validator maps). */
    fun conventionalRules(): Map<String, CommitlintRule> {
        val rules = LinkedHashMap<String, CommitlintRule>()
        fun add(name: String, level: Int, condition: String, vararg values: String) {
            rules[name] = CommitlintRule(name, level, condition, values.toList())
        }
        add("body-leading-blank", 1, "always")
        add("body-max-line-length", 2, "always", "100")
        add("footer-leading-blank", 1, "always")
        add("footer-max-line-length", 2, "always", "100")
        add("header-max-length", 2, "always", "100")
        add("header-trim", 2, "always")
        add("subject-case", 2, "never", "sentence-case", "start-case", "pascal-case", "upper-case")
        add("subject-empty", 2, "never")
        add("subject-full-stop", 2, "never", ".")
        add("type-case", 2, "always", "lower-case")
        add("type-empty", 2, "never")
        add(
            "type-enum", 2, "always",
            "build", "chore", "ci", "docs", "feat", "fix", "perf", "refactor", "revert", "style", "test",
        )
        return rules
    }

    // --- parsing -----------------------------------------------------------------------------

    private fun configFromObject(obj: JsonObject, source: String, types: List<CommitType>): CommitlintConfig {
        val rules = LinkedHashMap<String, CommitlintRule>()
        val unknownExtends = ArrayList<String>()
        for (entry in readStringList(obj.get("extends"))) {
            if (entry.trim() == CONVENTIONAL) {
                rules.putAll(conventionalRules())
            } else if (entry.isNotBlank()) {
                unknownExtends.add(entry.trim())
            }
        }
        val rulesObject = obj.get("rules")?.takeIf { it.isJsonObject }?.asJsonObject
        if (rulesObject != null) {
            for ((name, value) in rulesObject.entrySet()) {
                if (name !in SUPPORTED_RULES) continue
                val rule = parseRule(name, value) ?: continue
                rules[name] = rule
            }
        }
        val warnings = ArrayList<String>()
        if (unknownExtends.isNotEmpty()) {
            warnings.add(
                CommitHelperBundle.message("commitlint.config.unknownExtends", unknownExtends.joinToString(", ")),
            )
        }
        if (rules.isEmpty()) {
            val fallback = fallback(types)
            warnings.add(CommitHelperBundle.message("commitlint.config.noRules"))
            return fallback.copy(
                source = source,
                warning = warnings.joinToString(" "),
                fromFile = true,
            )
        }
        return CommitlintConfig(
            rules = rules,
            source = source,
            warning = warnings.joinToString(" ").ifBlank { null },
            fromFile = true,
        )
    }

    private fun parseRule(name: String, element: JsonElement): CommitlintRule? {
        if (element.isJsonPrimitive) return null // level-only means the rule is switched off
        val array = element as? JsonArray ?: return null
        if (array.size() == 0) return null
        val level = parseLevel(array[0]) ?: return null
        val condition = if (array.size() > 1 && array[1].isJsonPrimitive) {
            array[1].asString.trim().lowercase()
        } else {
            "always"
        }
        val values = ArrayList<String>()
        if (array.size() > 2) {
            val value = array[2]
            if (value.isJsonArray) {
                for (item in value.asJsonArray) {
                    if (item.isJsonPrimitive) values.add(item.asString)
                }
            } else if (value.isJsonPrimitive) {
                values.add(value.asString)
            }
        }
        return CommitlintRule(
            name = name,
            level = level,
            condition = if (condition == "never") "never" else "always",
            values = values,
        )
    }

    /** commitlint levels: 0 off, 1 warning, 2 error (numeric or named). */
    private fun parseLevel(element: JsonElement): Int? {
        if (element.isJsonPrimitive) {
            val primitive = element.asJsonPrimitive
            if (primitive.isNumber) return primitive.asInt.coerceIn(0, 2)
            if (primitive.isString) {
                return when (primitive.asString.trim().lowercase()) {
                    "0", "off", "disable", "disabled" -> 0
                    "1", "warn", "warning" -> 1
                    "2", "error", "err" -> 2
                    "true" -> 1
                    "false" -> 0
                    else -> null
                }
            }
        }
        return null
    }

    private fun readStringList(element: JsonElement?): List<String> {
        if (element == null || element.isJsonNull) return emptyList()
        if (element.isJsonArray) {
            return element.asJsonArray.mapNotNull { if (it.isJsonPrimitive) it.asString else null }
        }
        if (element.isJsonPrimitive) return listOf(element.asString)
        return emptyList()
    }

    private fun parseJson(text: String): JsonObject? {
        val element = JsonParser.parseString(text)
        return if (element.isJsonObject) element.asJsonObject else null
    }

    private fun parseYaml(text: String): JsonObject? {
        val loaderOptions = LoaderOptions()
        val loaded = Yaml(SafeConstructor(loaderOptions)).load<Any?>(text) ?: return null
        val tree = Gson().toJsonTree(loaded)
        return if (tree.isJsonObject) tree.asJsonObject else null
    }

    private fun readText(file: File): String? = try {
        file.readText(Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    private fun fallbackWithWarning(types: List<CommitType>, warning: String): CommitlintConfig =
        fallback(types).copy(warning = warning)
}
