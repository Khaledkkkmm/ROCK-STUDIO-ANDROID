package com.khaled.rockstudio.record

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RecordPhase {
    IDLE,
    COUNTDOWN,
    RECORDING,
    SAVING,
    ERROR
}

data class RecordUiState(
    val phase: RecordPhase = RecordPhase.IDLE,
    val elapsedSec: Int = 0,
    val countdownSec: Int = 0,
    val message: String = "",
    val lastSavedName: String = ""
)

object RecordingStateBus {
    private val _state = MutableStateFlow(RecordUiState())
    val state: StateFlow<RecordUiState> = _state.asStateFlow()

    val isRecording: Boolean
        get() = _state.value.phase == RecordPhase.RECORDING || _state.value.phase == RecordPhase.COUNTDOWN

    fun update(newState: RecordUiState) {
        _state.value = newState
    }

    fun setIdle(lastSaved: String = "", message: String = "") {
        _state.value = RecordUiState(
            phase = RecordPhase.IDLE,
            elapsedSec = 0,
            countdownSec = 0,
            message = message,
            lastSavedName = lastSaved
        )
    }

    fun setError(message: String) {
        _state.value = RecordUiState(
            phase = RecordPhase.ERROR,
            elapsedSec = 0,
            message = message
        )
    }
}
