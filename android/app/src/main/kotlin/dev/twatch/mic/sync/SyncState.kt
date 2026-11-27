package dev.twatch.mic.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SyncUiState(
    val running: Boolean = false,
    /** Short human-readable status, e.g. "Receiving clip 12 (40%)". */
    val status: String = "Idle",
    /** Last failure, shown until the next sync starts. */
    val error: String? = null,
    /** The watch rejected our bond: the UI offers a one-tap re-pair. */
    val needsRepair: Boolean = false,
)

/** Observable sync status shared between [SyncService] and the UI. */
class SyncState {
    private val _state = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = _state.asStateFlow()

    fun update(change: (SyncUiState) -> SyncUiState) = _state.update(change)
}
