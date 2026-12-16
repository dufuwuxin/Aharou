package com.aharou.feature.agent.domain.session

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.agent.presentation.MessageRole
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

@Singleton
class SessionForkUseCase @Inject constructor(
    private val sessions: SessionUseCase,
    private val messages: MessagePersistenceUseCase,
    private val messageDao: AgentMessageDao,
    @param:ApplicationContext private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun forkFromMessage(sourceId: String, messageId: String, workspaceFallback: String): String? {
        val source = sessions.getSessionById(sourceId) ?: return null
        val all = messageDao.getMessagesBySessionOnce(sourceId)
        val cut = all.indexOfFirst { it.id == messageId }
        if (cut < 0) return null
        val head = trimIncompleteTail(all.subList(0, cut + 1))
        if (head.none { it.id == messageId }) return null
        val fork = sessions.newSessionEntity(
            workspacePath = source.workspacePath.ifBlank { workspaceFallback },
            providerId = source.providerId,
            model = source.model,
            reasoningEffort = source.reasoningEffort,
            mode = source.mode
        ).copy(forkParentSessionId = source.id, forkAnchorMessageId = messageId)
        val copied = messages.restoreAll(head)
        val idMap = copied.associate { it.id to UUID.randomUUID().toString() }
        val entities = copied.map { entity ->
            entity.copy(
                id = idMap.getValue(entity.id),
                sessionId = fork.id,
                compactedBySummaryId = entity.compactedBySummaryId?.let { idMap[it] },
                variantGroupId = entity.variantGroupId?.let { idMap[it] ?: it }
            )
        }
        val storedFork = fork.copy(
            title = context.getString(R.string.chat_fork_title, source.title),
            modeBeforePlan = source.modeBeforePlan,
            totalInputTokens = entities.sumOf { it.inputTokens },
            totalOutputTokens = entities.sumOf { it.outputTokens },
            lastInputTokens = entities.lastOrNull { it.role == MessageRole.ASSISTANT.name }?.inputTokens ?: 0
        )
        messages.persistFork(storedFork, entities)
        return fork.id
    }

    private fun trimIncompleteTail(messages: List<AgentMessageEntity>): List<AgentMessageEntity> {
        var end = messages.size
        while (end > 0) {
            val last = messages[end - 1]
            val answered = messages.subList(0, end).mapNotNullTo(HashSet<String>()) { it.toolCallId }
            if (last.role == MessageRole.TOOL.name) {
                val resultId = last.toolCallId
                val owner = resultId?.let { rid ->
                    (end - 2 downTo 0).firstOrNull {
                        rid in messages[it].toolCallIds()
                    }
                }
                if (owner != null && messages[owner].toolCallIds().all { it in answered }) break
                end = owner ?: (end - 1)
                continue
            }
            val issued = last.toolCallIds()
            if (issued.isEmpty() || issued.all { it in answered }) break
            end--
        }
        return if (end <= 0) emptyList() else messages.take(end)
    }

    private fun AgentMessageEntity.toolCallIds(): Set<String> =
        toolCallsJson?.takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { json.decodeFromString<List<ToolCall>>(raw) }.getOrNull() }
            ?.mapTo(HashSet<String>()) { it.id }
            .orEmpty()
}
