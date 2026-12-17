package com.aharou.feature.agent.presentation

internal const val CONVERSATION_MAP_SUMMARY_LIMIT = 160

internal data class ConversationMapNode(
    val id: String,
    val startMessageId: String,
    val userSummary: String?,
    val timestamp: Long,
    val messageCount: Int,
    val assistantCount: Int,
    val toolCount: Int
)

internal data class ConversationMapProjection(
    val nodes: List<ConversationMapNode>,
    val loadedMessageCount: Int,
    val hasMore: Boolean
)

/** Each real user message anchors a turn; its message ID remains the navigation identity. */
internal fun projectConversationMap(
    messages: List<AgentUIMessage>,
    hasMore: Boolean
): ConversationMapProjection {
    val loadedMessageCount = messages.map { it.id }.toSet().size
    // A conflicting non-user record must not consume a navigation ID.
    val userIds = messages.asSequence()
        .filter { it.role == MessageRole.USER && !it.isInternalForConversationMap() }
        .map { it.id }.toSet()
    val seen = HashSet<String>()
    val nodes = mutableListOf<ConversationMapNode>()
    var currentUser: AgentUIMessage? = null
    var assistantCount = 0
    var toolCount = 0

    fun finishTurn() {
        val user = currentUser ?: return
        val summary = user.content.take(n = CONVERSATION_MAP_SUMMARY_LIMIT * 3)
            .replace(Regex("\\s+"), " ").trim().take(CONVERSATION_MAP_SUMMARY_LIMIT)
        nodes.add(ConversationMapNode(
            id = user.id,
            startMessageId = user.id,
            userSummary = summary,
            timestamp = user.timestamp,
            messageCount = 1 + assistantCount + toolCount,
            assistantCount = assistantCount,
            toolCount = toolCount
        ))
    }

    for (message in messages) {
        if (message.isInternalForConversationMap() ||
            (message.role != MessageRole.USER && message.id in userIds) || !seen.add(message.id)
        ) continue

        when (message.role) {
            MessageRole.USER -> {
                finishTurn()
                currentUser = message
                assistantCount = 0
                toolCount = 0
            }
            MessageRole.ASSISTANT -> if (currentUser != null) assistantCount++
            MessageRole.TOOL -> if (currentUser != null) toolCount++
        }
    }
    finishTurn()
    return ConversationMapProjection(nodes, loadedMessageCount, hasMore)
}

private fun AgentUIMessage.isInternalForConversationMap(): Boolean =
    isCompactionMarker || isContextSummary || isCompactionFailure || isSamplingLoopStop || isBackgroundNotification
