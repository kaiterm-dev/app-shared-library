package dev.kaiterm.shared.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object WorkspaceChanges {
    private val _version = MutableStateFlow(0L)
    val version = _version.asStateFlow()
    private val _conflictVersion = MutableStateFlow(0L)
    val conflictVersion = _conflictVersion.asStateFlow()
    private val _syncStatusVersion = MutableStateFlow(0L)
    val syncStatusVersion = _syncStatusVersion.asStateFlow()

    fun documentSaved() {
        _version.update { it + 1 }
    }

    fun conflictDetected() {
        _conflictVersion.update { it + 1 }
    }

    fun syncStatusChanged() {
        _syncStatusVersion.update { it + 1 }
    }

}
