package com.aharou.feature.agent.presentation

internal fun shouldApplyWorkspaceChange(
    path: String,
    selectedSessionWorkspace: String,
    selection: SessionSelectionState,
    force: Boolean,
): Boolean = force || (selection.targetWorkspace?.let { it == path }
    ?: (!selection.pending && (selectedSessionWorkspace.isBlank() || selectedSessionWorkspace == path)))

internal data class SessionSelectionState(
    val epoch: Long = 0,
    val pending: Boolean = false,
    val targetWorkspace: String? = null,
) {
    fun begin() = copy(epoch = epoch + 1, pending = true, targetWorkspace = null)
    fun expectWorkspace(requestEpoch: Long, path: String) =
        if (epoch == requestEpoch) copy(targetWorkspace = path) else this
    fun supersede() = copy(epoch = epoch + 1, pending = false, targetWorkspace = null)
    fun finish(requestEpoch: Long) = if (epoch == requestEpoch) copy(pending = false) else this
    fun onWorkspaceChange(currentPath: String, path: String, selectedPath: String, force: Boolean) =
        if (path.isBlank() || !shouldApplyWorkspaceChange(path, selectedPath, this, force)) null
        else when {
            force -> supersede()
            currentPath == path && pending && targetWorkspace == path -> finish(epoch)
            currentPath == path -> this
            targetWorkspace == path -> finish(epoch)
            else -> supersede()
        }
}
