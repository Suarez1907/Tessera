package com.suarez.coder.ui.agentroom

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.suarez.coder.vps.AgentRoomClient
import com.suarez.coder.vps.AgentRoomMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class AgentRoomViewModel(
    private val client: AgentRoomClient,
) : ViewModel() {
    private val _state = MutableStateFlow(AgentRoomUiState())
    val state: StateFlow<AgentRoomUiState> = _state.asStateFlow()

    private var streamJob: Job? = null
    private var refreshJob: Job? = null
    private var sendGeneration = 0

    init {
        refresh()
        connect()
    }

    fun selectRoom(room: String) {
        val clean = room.trim().removePrefix("#")
        if (clean !in AGENT_ROOM_CHANNELS || clean == _state.value.selectedRoom) return
        streamJob?.cancel()
        refreshJob?.cancel()
        sendGeneration++
        _state.update {
            it.copy(
                selectedRoom = clean,
                messages = emptyList(),
                loading = true,
                connected = false,
                connecting = false,
                sending = false,
                error = null,
            )
        }
        refresh()
        connect()
    }

    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob =
            viewModelScope.launch {
                val room = _state.value.selectedRoom
                _state.update { it.copy(loading = it.messages.isEmpty(), refreshing = true, error = null) }
                try {
                    val status = client.fetchStatus()
                    val history = client.fetchMessages(room)
                    if (room != _state.value.selectedRoom) return@launch
                    _state.update { current ->
                        val knownChannels = current.channels.associateBy { it.room }
                        val mergedChannels =
                            AGENT_ROOM_CHANNELS.map { name ->
                                status.channels.firstOrNull { it.room == name }
                                    ?: knownChannels[name]
                                    ?: com.suarez.coder.vps
                                        .AgentRoomChannelStatus(name)
                            }
                        current.copy(
                            channels = mergedChannels,
                            activeLocks = status.activeLocks,
                            messages = mergeAgentRoomMessages(current.messages, history.messages),
                            loading = false,
                            refreshing = false,
                            error = null,
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            error = friendlyError(t),
                        )
                    }
                }
            }
    }

    /** Starts (or manually restarts) the live SSE connection with bounded reconnect backoff. */
    fun connect() {
        streamJob?.cancel()
        val room = _state.value.selectedRoom
        streamJob =
            viewModelScope.launch {
                var attempt = 0
                while (isActive) {
                    _state.update { it.copy(connecting = true, connected = false) }
                    try {
                        client.streamEvents(
                            room = room,
                            tail = 20,
                            onMessage = { message -> acceptLiveMessage(room, message) },
                            onError = { /* the outer loop performs the reconnect */ },
                            onConnected = {
                                _state.update { it.copy(connected = true, connecting = false, error = null) }
                                if (attempt > 0) {
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { refresh() }
                                }
                            },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        _state.update { it.copy(error = friendlyError(t)) }
                    }
                    if (!isActive) break
                    _state.update {
                        it.copy(
                            connecting = false,
                            connected = false,
                            error = it.error ?: "Canlı bağlantı kesildi. Yeniden bağlanılıyor.",
                        )
                    }
                    attempt = (attempt + 1).coerceAtMost(6)
                    delay((1_000L * (1L shl (attempt - 1))).coerceAtMost(30_000L))
                }
            }
    }

    fun reconnect() {
        refresh()
        connect()
    }

    fun sendMessage(body: String) {
        val clean = body.trim()
        if (clean.isEmpty() || _state.value.sending) return
        val room = _state.value.selectedRoom
        val generation = ++sendGeneration
        _state.update { it.copy(sending = true, error = null) }
        viewModelScope.launch {
            try {
                val sent = client.sendMessage(room = room, sender = "Sen", body = clean)
                if (sendGeneration == generation) acceptLiveMessage(room, sent)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { if (sendGeneration == generation) it.copy(error = friendlyError(t)) else it }
            } finally {
                _state.update { if (sendGeneration == generation) it.copy(sending = false) else it }
            }
        }
    }

    private fun acceptLiveMessage(
        room: String,
        message: AgentRoomMessage,
    ) {
        if (room != _state.value.selectedRoom) return
        if (message.room.isNotBlank() && message.room != room) return
        _state.update {
            it.copy(
                messages = mergeAgentRoomMessages(it.messages, listOf(message)),
            )
        }
    }

    private fun friendlyError(error: Throwable): String =
        when (error) {
            is com.suarez.coder.vps.AgentRoomException -> {
                "Ajan Odası bağlantısı kurulamadı (HTTP ${error.code})."
            }

            else -> {
                "Ajan Odası bağlantısı kurulamadı. VPS adresini ve ağ bağlantısını kontrol edin."
            }
        }

    override fun onCleared() {
        streamJob?.cancel()
        refreshJob?.cancel()
        super.onCleared()
    }

    companion object {
        fun factory(
            baseUrl: String,
            token: String,
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    require(modelClass.isAssignableFrom(AgentRoomViewModel::class.java))
                    return AgentRoomViewModel(AgentRoomClient(baseUrl = baseUrl, token = token)) as T
                }
            }
    }
}
