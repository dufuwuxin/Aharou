package com.aharou.feature.settings.presentation.component

import androidx.compose.runtime.saveable.Saver
import com.aharou.feature.agent.domain.context.ContextCategory
import com.aharou.feature.agent.domain.context.ContextEntry
import com.aharou.feature.agent.domain.context.ContextKind
import com.aharou.feature.agent.domain.context.ContextLoad
import com.aharou.feature.agent.domain.context.ContextOrigin
import com.aharou.feature.agent.domain.context.WorldbookRules
import com.aharou.feature.agent.domain.memory.MemoryScope
import com.aharou.feature.settings.presentation.ContextEditorDraft

private object ContextEntryFieldIndex {
    const val ID = 0
    const val TITLE = 1
    const val DESCRIPTION = 2
    const val CONTENT = 3
    const val SCOPE = 4
    const val KIND = 5
    const val LOADING = 6
    const val ORIGIN = 7
    const val SOURCE_LABEL = 8
    const val VERSION = 9
    const val EDITABLE = 10
    const val PENDING = 11
    const val ENABLED = 12
    const val CATEGORY = 13
    const val FOLDER = 14
    const val SESSION_ID = 15
    const val WORKSPACE_ROOT = 16
    const val REQUEST_KEY = 17
    const val WORLD_BOOK_RULES = 18
    const val LEGACY_KEYWORDS_START = REQUEST_KEY + 1
    const val CURRENT_KEYWORDS_START = WORLD_BOOK_RULES + 1
}

internal val ContextEntryStateSaver = Saver<ContextEntry?, ArrayList<String>>(
    save = { entry -> entry?.let {
        arrayListOf("context-entry-v2", it.id, it.title, it.description, it.content, it.scope.name, it.kind.name,
            it.loading.name,
            it.origin.name, it.sourceLabel, it.version, it.editable.toString(), it.pending.toString(),
            it.enabled.toString(), it.category.name, it.folder, it.sessionId.orEmpty(), it.workspaceRoot.orEmpty(),
                it.requestKey.orEmpty(), it.worldbook.toJson()).apply { addAll(it.keywords) }
    } ?: arrayListOf() },
    restore = { saved -> if (saved.isEmpty()) null else runCatching {
        val current = saved[0] == "context-entry-v2"
        val value = if (current) saved.drop(1) else saved
        ContextEntry(value[ContextEntryFieldIndex.ID], value[ContextEntryFieldIndex.TITLE],
            value[ContextEntryFieldIndex.DESCRIPTION], value[ContextEntryFieldIndex.CONTENT],
            MemoryScope.valueOf(value[ContextEntryFieldIndex.SCOPE]),
            ContextKind.valueOf(value[ContextEntryFieldIndex.KIND]), ContextLoad.valueOf(value[ContextEntryFieldIndex
                .LOADING]), ContextOrigin.valueOf(value[ContextEntryFieldIndex.ORIGIN]),
            value[ContextEntryFieldIndex.SOURCE_LABEL], value[ContextEntryFieldIndex.VERSION],
                value[ContextEntryFieldIndex.EDITABLE].toBoolean(), value[ContextEntryFieldIndex.PENDING].toBoolean(),
                value[ContextEntryFieldIndex.ENABLED].toBoolean(),
            requireNotNull(ContextCategory.from(value[ContextEntryFieldIndex.CATEGORY])),
                value[ContextEntryFieldIndex.FOLDER],
            value[ContextEntryFieldIndex.SESSION_ID].ifBlank {
                null
            },
            value[ContextEntryFieldIndex.WORKSPACE_ROOT].ifBlank {
                null
            },
            value.getOrNull(ContextEntryFieldIndex.REQUEST_KEY)?.ifBlank { null },
            keywords = value.drop(if (current) ContextEntryFieldIndex.CURRENT_KEYWORDS_START else ContextEntryFieldIndex
                .LEGACY_KEYWORDS_START),
            worldbook = if (current) WorldbookRules.fromJson(value[ContextEntryFieldIndex
                .WORLD_BOOK_RULES]) else WorldbookRules())
    }.getOrNull() },
)

internal val ContextEditorDraftSaver = Saver<ContextEditorDraft, ArrayList<String>>(
    save = { ArrayList(it.savedFields()) },
    restore = { runCatching { ContextEditorDraft.restore(it) }.getOrNull() },
)
