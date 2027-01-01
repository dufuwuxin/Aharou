package com.aharou.feature.backup.data

import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.backup.domain.ChatSessionDto

internal fun ChatSessionEntity.toDto() = ChatSessionDto(
    id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
    mode = (AgentMode.fromStored(mode) ?: AgentMode.BUILD).name,
    modeBeforePlan = AgentMode.fromStored(modeBeforePlan)?.name, reasoningEffort = reasoningEffort,
    providerId = providerId, model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
    forkParentSessionId = forkParentSessionId, forkAnchorMessageId = forkAnchorMessageId
)

internal fun ChatSessionDto.toEntity() = ChatSessionEntity(
    id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
    // Backup data cannot replace an explicit ALL selection in the session UI.
    mode = (AgentMode.fromStored(mode) ?: AgentMode.BUILD)
        .let { if (it == AgentMode.ALL) AgentMode.AUTO else it }.name,
    modeBeforePlan = AgentMode.fromStored(modeBeforePlan)
        ?.let { if (it == AgentMode.ALL) AgentMode.AUTO else it }?.name, reasoningEffort = reasoningEffort,
    providerId = providerId, model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
    forkParentSessionId = forkParentSessionId, forkAnchorMessageId = forkAnchorMessageId
)
