package dev.lethewind.picocu.copilot

import dev.lethewind.picocu.TreeSnapshotResponse
import dev.lethewind.picocu.UiNodeDto
import java.net.URI
import java.util.Locale

enum class ExtractedItemKind(val wireName: String) {
    URL("url"),
    CODE("code"),
    ERROR_TRACE("error_trace"),
}

data class ExtractedItem(
    val kind: ExtractedItemKind,
    val text: String,
    val host: String? = null,
    val fromModel: Boolean = false,
    val sourceRef: String? = null,
) {
    val disclaimer: String? get() = if (fromModel) MODEL_DISCLAIMER else null

    companion object {
        const val MODEL_DISCLAIMER = "可能有误"
    }
}

/**
 * Extracts http/https URLs (with standalone host), code blocks / multi-line monospace snippets,
 * and error stack traces from sanitized accessibility UI trees.
 */
object ScreenExtractor {
    private const val REDACTED_PLACEHOLDER = "[REDACTED]"
    private val URL_REGEX = Regex("""https?://[^\s<>"'`\u3000-\u303F\uFF00-\uFFEF]+""", RegexOption.IGNORE_CASE)
    private val FENCED_CODE_REGEX = Regex("""```[a-zA-Z0-9_+-]*\r?\n([\s\S]*?)```""")
    private val JAVA_STACK_LINE_REGEX = Regex("""^\s*at\s+[a-zA-Z0-9_.$]+\([^)]+\)""")
    private val EXCEPTION_HEADER_REGEX = Regex(
        """(?i)(FATAL EXCEPTION|Caused by:|Traceback \(most recent call last\):|\b[A-Za-z0-9_.]*(Exception|Error)\b\s*:)""",
    )
    private val CODE_KEYWORD_REGEX = Regex(
        """(?m)^\s*(fun |class |interface |object |val |var |def |import |from |package |public |private |const |let |function |return |SELECT |INSERT |UPDATE |curl |adb |git |python3? |npm |docker |kubectl )""",
    )
    private val TRAILING_URL_PUNCT = setOf('.', ',', ';', ':', ')', ']', '}', '!', '?', '"', '\'')

    fun extractFromTree(tree: TreeSnapshotResponse): List<ExtractedItem> {
        val roots = tree.windows.mapNotNull { it.root }
        return extractFromNodes(roots)
    }

    fun extractFromNodes(roots: List<UiNodeDto>): List<ExtractedItem> {
        val results = mutableListOf<ExtractedItem>()
        val seen = LinkedHashSet<Pair<ExtractedItemKind, String>>()

        fun addUnique(item: ExtractedItem) {
            val key = item.kind to item.text
            if (seen.add(key)) {
                results.add(item)
            }
        }

        fun visit(node: UiNodeDto) {
            if (!node.password) {
                val texts = listOfNotNull(node.text, node.contentDescription)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.contains(REDACTED_PLACEHOLDER) }

                for (raw in texts) {
                    for (urlItem in extractUrls(raw, node.ref)) {
                        addUnique(urlItem)
                    }
                    extractErrorTrace(raw, node.ref)?.let { addUnique(it) }
                    for (codeItem in extractCodeBlocks(raw, node.ref, node.className)) {
                        addUnique(codeItem)
                    }
                }
            }
            for (child in node.children) {
                visit(child)
            }
        }

        for (root in roots) {
            visit(root)
        }
        return results
    }

    fun extractUrls(text: String, sourceRef: String? = null, fromModel: Boolean = false): List<ExtractedItem> {
        if (text.contains(REDACTED_PLACEHOLDER)) return emptyList()
        val items = mutableListOf<ExtractedItem>()
        for (match in URL_REGEX.findAll(text)) {
            val cleaned = trimTrailingUrlPunctuation(match.value)
            val parsedHost = parseAllowedHttpHost(cleaned) ?: continue
            items.add(
                ExtractedItem(
                    kind = ExtractedItemKind.URL,
                    text = cleaned,
                    host = parsedHost,
                    fromModel = fromModel,
                    sourceRef = sourceRef,
                ),
            )
        }
        return items
    }

    fun parseAllowedHttpHost(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")
        if (host.isNullOrEmpty()) return null
        return host.lowercase(Locale.ROOT)
    }

    private fun extractErrorTrace(text: String, sourceRef: String?): ExtractedItem? {
        val lines = text.lines()
        val hasExceptionHeader = EXCEPTION_HEADER_REGEX.containsMatchIn(text)
        val stackFrameCount = lines.count { JAVA_STACK_LINE_REGEX.containsMatchIn(it) || it.trimStart().startsWith("File \"") }
        if (hasExceptionHeader && (lines.size >= 2 || stackFrameCount >= 1)) {
            return ExtractedItem(
                kind = ExtractedItemKind.ERROR_TRACE,
                text = text.trim(),
                host = null,
                fromModel = false,
                sourceRef = sourceRef,
            )
        }
        if (stackFrameCount >= 2) {
            return ExtractedItem(
                kind = ExtractedItemKind.ERROR_TRACE,
                text = text.trim(),
                host = null,
                fromModel = false,
                sourceRef = sourceRef,
            )
        }
        return null
    }

    private fun extractCodeBlocks(text: String, sourceRef: String?, className: String?): List<ExtractedItem> {
        // Avoid duplicating pure stack traces as code blocks
        if (extractErrorTrace(text, sourceRef) != null) return emptyList()

        val fencedMatches = FENCED_CODE_REGEX.findAll(text).toList()
        if (fencedMatches.isNotEmpty()) {
            return fencedMatches.mapNotNull { m ->
                val body = m.groupValues[1].trim()
                if (body.isEmpty()) null
                else ExtractedItem(
                    kind = ExtractedItemKind.CODE,
                    text = body,
                    host = null,
                    fromModel = false,
                    sourceRef = sourceRef,
                )
            }
        }

        if (looksLikeCode(text, className)) {
            return listOf(
                ExtractedItem(
                    kind = ExtractedItemKind.CODE,
                    text = text.trim(),
                    host = null,
                    fromModel = false,
                    sourceRef = sourceRef,
                ),
            )
        }
        return emptyList()
    }

    private fun looksLikeCode(text: String, className: String?): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 8) return false
        // Pure URL is handled by extractUrls
        if (URL_REGEX.matches(trimmed)) return false

        val lines = trimmed.lines()
        val hasCodeKeyword = CODE_KEYWORD_REGEX.containsMatchIn(trimmed)
        if (hasCodeKeyword) return true

        val isMultiLine = lines.size >= 2
        if (isMultiLine) {
            val indentedLines = lines.count { it.startsWith("  ") || it.startsWith("\t") }
            val codeSymbols = trimmed.count { it in "{}[]();=<>" }
            if (indentedLines >= 1 && codeSymbols >= 2) return true
            if ((trimmed.startsWith("{") && trimmed.endsWith("}")) || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                return true
            }
            if (className != null && (className.contains("Code", ignoreCase = true) || className.contains("Mono", ignoreCase = true))) {
                return true
            }
        }
        return false
    }

    private fun trimTrailingUrlPunctuation(raw: String): String {
        var end = raw.length
        while (end > 0 && raw[end - 1] in TRAILING_URL_PUNCT) {
            // Preserve balanced closing parentheses inside URLs like Wikipedia links
            if (raw[end - 1] == ')') {
                val slice = raw.substring(0, end)
                val opens = slice.count { it == '(' }
                val closes = slice.count { it == ')' }
                if (opens >= closes) break
            }
            end--
        }
        return raw.substring(0, end)
    }
}
