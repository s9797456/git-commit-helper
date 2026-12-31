package com.caye.commithelper.filter

import com.caye.commithelper.model.FileChange
import com.caye.commithelper.model.FilterResult

/**
 * Noise-file rules. Pure logic, no IDE dependencies, fully unit-testable.
 */
object ExclusionRules {
    private val BINARY_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "gif", "bmp", "ico", "icns", "webp", "tiff", "svgz",
        "pdf", "zip", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "war", "ear",
        "class", "so", "dylib", "dll", "exe", "bin", "o", "a", "lib",
        "woff", "woff2", "ttf", "otf", "eot",
        "mp3", "mp4", "mov", "avi", "mkv", "wav", "flac", "webm",
        "sqlite", "db", "realm", "keystore", "jks", "p12", "pfx",
    )

    private val EXCLUDED_FILE_NAMES = setOf(
        "package-lock.json", "pnpm-lock.yaml", "yarn.lock", "npm-shrinkwrap.json",
        "Gemfile.lock", "poetry.lock", "Pipfile.lock", "Cargo.lock", "composer.lock",
        "go.sum", "gradle.lockfile", "packages.lock.json", "Podfile.lock",
        ".ds_store", "thumbs.db",
    )

    private val EXCLUDED_DIR_SEGMENTS = setOf(
        "node_modules", "dist", "build", "out", "target", "vendor",
        ".gradle", ".idea", "__pycache__", ".venv", "venv", ".next", ".nuxt",
        "coverage", ".pytest_cache", ".mypy_cache", "DerivedData", "Pods",
    )

    private val EXCLUDED_SUFFIXES = listOf(
        ".min.js", ".min.css", ".map", ".generated.kt", ".generated.java",
        ".generated.ts", ".g.dart", ".freezed.dart", ".designer.cs",
    )

    private val SNAPSHOT_DIR_MARKERS = listOf("__snapshots__", "/snapshots/")

    fun isBinaryPath(path: String): Boolean {
        val name = path.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext.isNotEmpty() && ext in BINARY_EXTENSIONS
    }

    /** @param extraGlobs user-configured glob patterns, `*` = any chars, `**` = any path chars.
     *  A pattern without `/` also matches the file name at any depth (gitignore-like comfort). */
    fun isExcluded(path: String, extraGlobs: List<String> = emptyList()): Boolean {
        val normalized = path.replace('\\', '/')
        val lower = normalized.lowercase()
        val baseName = normalized.substringAfterLast('/')
        val name = baseName.lowercase()

        if (isBinaryPath(normalized)) return true
        if (name in EXCLUDED_FILE_NAMES) return true
        if (EXCLUDED_SUFFIXES.any { lower.endsWith(it) }) return true
        if (EXCLUDED_DIR_SEGMENTS.any { segment -> normalized.split('/').any { it == segment } }) return true
        if (SNAPSHOT_DIR_MARKERS.any { normalized.contains(it) }) return true
        if (lower.endsWith(".snap")) return true
        return extraGlobs.any { glob ->
            val pattern = glob.trim()
            if (pattern.isEmpty()) {
                false
            } else if (pattern.contains('/')) {
                globToRegex(pattern).matches(normalized)
            } else {
                globToRegex(pattern).matches(baseName)
            }
        }
    }

    /** Minimal, predictable glob support: `**` crosses `/`, `*` does not. */
    fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            val c = glob[i]
            when {
                c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                    sb.append(".*"); i += 2
                    if (i < glob.length && glob[i] == '/') i++
                }
                c == '*' -> { sb.append("[^/]*"); i++ }
                c == '?' -> { sb.append("[^/]"); i++ }
                c in ".^$+{}[]()|\\" -> { sb.append('\\').append(c); i++ }
                else -> { sb.append(c); i++ }
            }
        }
        sb.append("$")
        return Regex(sb.toString())
    }
}

/**
 * Turns the raw change set into the diff text actually sent to the model.
 *
 * Order of operations: drop noise files -> truncate each file -> spend the global
 * character budget on the biggest changes -> emit an explicit sampling note.
 */
object DiffFilter {

    const val TRUNCATION_MARKER = "... [truncated %d more lines]"

    fun filter(
        files: List<FileChange>,
        maxLinesPerFile: Int,
        maxTotalChars: Int,
        extraExcludes: List<String> = emptyList(),
    ): FilterResult {
        val kept = ArrayList<FileChange>(files.size)
        val omitted = ArrayList<String>()

        for (f in files) {
            if (f.binary || ExclusionRules.isExcluded(f.path, extraExcludes)) {
                omitted.add(f.path)
            } else {
                kept.add(f)
            }
        }

        val prepared = kept.map { truncate(it, maxLinesPerFile) }
        // Fair per-file allocation: every file gets a share of the total budget, leftovers
        // flow to the larger files instead of a first-come-first-served spend on the biggest.
        val withDiff = prepared.filter { it.diffText.isNotEmpty() }
        val withoutDiff = prepared.filter { it.diffText.isEmpty() }
        val blocks = withDiff.map { renderBlock(it) }
        val shares = fairShares(blocks.map { it.length }, maxTotalChars)

        val included = ArrayList<FileChange>(prepared.size)
        val truncated = ArrayList<String>()
        val sb = StringBuilder()
        for (i in withDiff.indices) {
            val file = withDiff[i]
            val block = blocks[i]
            val share = shares[i]
            if (share <= 0) {
                omitted.add(file.path)
                continue
            }
            if (share >= block.length) {
                sb.append(block)
                included.add(file)
            } else {
                sb.append(truncateBlock(block, share))
                truncated.add(file.path)
                included.add(file)
            }
        }
        // No diff content collected: file list only, keep it (cheap).
        included.addAll(withoutDiff)

        val sampled = omitted.isNotEmpty() || truncated.isNotEmpty()
        val fileList = renderFileList(kept)
        val diffText = buildString {
            if (sampled) {
                append("NOTE: diff is sampled. Included ")
                append(included.size).append(" of ").append(files.size)
                append(" changed files; ").append(omitted.size)
                append(" file(s) omitted (noise rules or size limits): ")
                append(omitted.sorted().take(50).joinToString(", "))
                if (omitted.size > 50) append(", ...")
                if (truncated.isNotEmpty()) {
                    append("\n").append(truncated.size)
                    append(" file(s) truncated to fit the shared diff budget: ")
                    append(truncated.sorted().take(50).joinToString(", "))
                }
                append("\n\n")
            }
            append(sb)
        }

        return FilterResult(
            included = included,
            omittedFiles = omitted,
            diffText = diffText,
            fileListText = fileList,
            sampled = sampled,
            totalFilesSeen = files.size,
        )
    }

    /**
     * Water-filling allocation: each file gets an equal share of the remaining budget, and any
     * unused part (a small file) flows to the bigger files. Total is always <= [budget].
     */
    internal fun fairShares(demands: List<Int>, budget: Int): IntArray {
        val shares = IntArray(demands.size)
        val order = demands.indices.sortedBy { demands[it] }
        var remaining = budget.coerceAtLeast(0)
        var count = demands.size
        for (index in order) {
            if (count <= 0) break
            val share = remaining / count
            if (demands[index] <= share) {
                shares[index] = demands[index]
                remaining -= demands[index]
            } else {
                shares[index] = share
                remaining -= share
            }
            count--
        }
        return shares
    }

    /** Cuts a rendered diff block at a line boundary and adds a truncation marker. */
    internal fun truncateBlock(block: String, limit: Int): String {
        if (limit <= 0) return ""
        if (block.length <= limit) return block
        val marker = "\n... [truncated to fit the shared diff budget]\n"
        val room = limit - marker.length
        if (room <= 0) return block.take(limit)
        val cut = block.take(room)
        val at = cut.lastIndexOf('\n')
        val body = if (at >= 0) cut.substring(0, at) else cut
        return body + marker
    }

    fun truncate(file: FileChange, maxLinesPerFile: Int): FileChange {
        if (maxLinesPerFile <= 0 || file.diffText.isEmpty()) return file
        val lines = file.diffText.split('\n')
        if (lines.size <= maxLinesPerFile) return file
        val keptLines = lines.take(maxLinesPerFile)
        val dropped = lines.size - maxLinesPerFile
        val text = keptLines.joinToString("\n") + "\n" + TRUNCATION_MARKER.format(dropped) + "\n"
        return file.copy(diffText = text)
    }

    fun renderBlock(file: FileChange): String = buildString {
        append("--- ").append(file.path).append('\n')
        append("+++ ").append(file.path).append(" (").append(file.kind.name.lowercase())
        append(", +").append(file.added).append("/-").append(file.removed).append(")\n")
        append(file.diffText)
        if (!file.diffText.endsWith("\n")) append('\n')
        append('\n')
    }

    fun renderFileList(files: List<FileChange>): String =
        files.sortedBy { it.path }.joinToString("\n") { f ->
            "${f.kind.name.lowercase()} ${f.path} (+${f.added}/-${f.removed})"
        }
}
