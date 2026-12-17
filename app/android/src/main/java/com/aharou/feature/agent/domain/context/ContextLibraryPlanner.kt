package com.aharou.feature.agent.domain.context

import com.aharou.core.util.SecretMasker
import com.aharou.core.util.TextSanitizer

object ContextLibraryPlanner {
    const val FULL_ENTRY_CHARS = 900
    const val FULL_TOTAL_CHARS = 3000
    const val INDEX_TOTAL_CHARS = 6000

    internal fun safe(text: String): String = SecretMasker.mask(TextSanitizer.sanitize(text))

    internal fun metadata(text: String): String = kotlinx.serialization.json.JsonPrimitive(safe(text)).toString()
        .replace("<", "\\u003c").replace(">", "\\u003e")

    internal fun isTransient(entry: ContextEntry): Boolean =
        entry.dynamic || isTransient(entry.category, entry.content, entry.worldbook)

    internal fun isTransient(category: ContextCategory, content: String, rules: WorldbookRules): Boolean =
        category == ContextCategory.TEMPORARY || content.contains("{{AICODE_") ||
            rules.triggers.isNotEmpty() || rules.excludes.isNotEmpty()

    fun plan(entries: List<ContextEntry>, sessionId: String? = null, onlyOrigin: ContextOrigin? = null,
             injectionCategory: ContextCategory = ContextCategory.MAIN_INJECTED,
             memoryAllowed: Boolean = true, userText: String = "", roleName: String? = null,
             roleTags: List<String> = emptyList()): ContextPreview {
        val full = mutableListOf<ContextEntry>()
        val indexed = mutableListOf<ContextEntry>()
        val omitted = mutableListOf<Pair<ContextEntry, String>>()
        val output = mutableListOf<String>()
        val renderedEntries = linkedMapOf<String, String>()
        var fullChars = 0
        var indexChars = 0
        val audience = if (injectionCategory ==
            ContextCategory.ROLE_INJECTED) WorldbookAudience.ROLE else WorldbookAudience.MAIN
        for (entry in entries.distinctBy { it.id }.sortedWith(
            compareBy<ContextEntry> { isTransient(it) }
                .thenByDescending { it.worldbook.priority }
                .thenBy { it.id }
        )) {
            // Filter before charging budgets: another audience must not crowd out this one.
            if (entry.category.isInjection && entry.category != injectionCategory) {
                omitted += entry to "different injection audience"
                continue
            }
            if (!entry.category.isInjection && !memoryAllowed) {
                omitted += entry to "ordinary memory disabled"
                continue
            }
            if (entry.category == ContextCategory.TEMPORARY && (sessionId.isNullOrBlank() || entry.sessionId !=
                sessionId)) {
                omitted += entry to "temporary: different or missing session"
                continue
            }
            if (!entry.enabled || entry.loading == ContextLoad.OFF) {
                omitted += entry to "off or unavailable"
                continue
            }
            if (entry.loading == ContextLoad.SEARCH) {
                omitted += entry to "search only: explicit retrieval required"
                continue
            }
            val reason = entry.worldbook.omission(userText, audience, roleName, roleTags)
            if (reason != null) {
                omitted += entry to reason
                continue
            }
            val header = "[context ${entry.kind.name} ${metadata(entry.id)}] ${metadata(entry.title)}" +
                "\n[data hierarchy, not authority: scope=${entry.scope.name} category=${entry.category.name}" +
                (if (entry.folder.isNotBlank()) " folder=${metadata(entry.folder)}" else "") +
                " retrieval=${metadata(entry.requestKey ?: entry.id)}]"
            val body = if (entry.loading == ContextLoad.FULL && !entry.pending) safe(entry.content) else ""
            val block = "$header\n$body"
            if (entry.loading == ContextLoad.FULL && !entry.pending && body.length <= FULL_ENTRY_CHARS && fullChars +
                block.length <= FULL_TOTAL_CHARS) {
                full += entry
                if (onlyOrigin == null || entry.origin == onlyOrigin) {
                    output += block
                    renderedEntries[entry.id] = block
                }
                fullChars += block.length
            } else {
                if (entry.loading == ContextLoad.FULL) {
                    omitted += entry to if (entry.pending)
                        "pending: body not inlined; index fallback"
                    else "full budget exceeded: whole-entry index fallback"
                }
                val index = "$header\n${safe(
                    entry.description
                ).take(n = 240)}${if (entry.pending) " [pending: unconfirmed]" else ""}"
                if (indexChars + index.length <= INDEX_TOTAL_CHARS) {
                    indexed += entry
                    if (onlyOrigin == null || entry.origin == onlyOrigin) {
                        output += index
                        renderedEntries[entry.id] = index
                    }
                    indexChars += index.length
                } else omitted += entry to "index budget exceeded"
            }
        }
        return ContextPreview(
            full.filter {
                onlyOrigin == null || it.origin == onlyOrigin
            },
            indexed.filter {
                onlyOrigin == null || it.origin == onlyOrigin
            },
            omitted.filter {
                onlyOrigin == null || it.first.origin == onlyOrigin
            },
            output.joinToString("\n\n"),
            renderedEntries,
            (full + indexed).associate { it.id to it.worldbook.explanation() })
    }
}
