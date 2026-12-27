package com.aharou.feature.backup.data

import com.aharou.feature.agent.data.local.entity.TodoItemEntity
import com.aharou.feature.backup.domain.RemoteMountDto
import com.aharou.feature.backup.domain.TodoItemDto
import com.aharou.feature.workspace.data.local.entity.RemoteMountEntity

internal fun RemoteMountEntity.toDto() = RemoteMountDto(id, connectionId, remotePath, localMountPath, isActive, autoConnect)
internal fun RemoteMountDto.toEntity() = RemoteMountEntity(id, connectionId, remotePath, localMountPath, isActive, autoConnect)

internal fun TodoItemEntity.toDto() = TodoItemDto(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)
internal fun TodoItemDto.toEntity() = TodoItemEntity(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)
