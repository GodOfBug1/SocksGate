package com.example.firstandroidapp.vpn

import com.example.firstandroidapp.data.EngineState
import com.example.firstandroidapp.data.EngineStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

object EngineStateHolder {
  private val _status = MutableStateFlow(EngineStatus())
  val status: StateFlow<EngineStatus> = _status.asStateFlow()

  fun update(transform: (EngineStatus) -> EngineStatus) {
    _status.update(transform)
  }

  fun reset(socksEndpoint: String = _status.value.socksEndpoint) {
    _status.value = EngineStatus(
      state = EngineState.DISCONNECTED,
      socksEndpoint = socksEndpoint,
    )
  }

  fun onConnectionOpened() {
    _status.update { it.copy(activeConnections = it.activeConnections + 1) }
  }

  fun onConnectionClosed() {
    _status.update { it.copy(activeConnections = (it.activeConnections - 1).coerceAtLeast(0)) }
  }

  fun addTraffic(bytesInDelta: Long, bytesOutDelta: Long) {
    if (bytesInDelta == 0L && bytesOutDelta == 0L) return
    _status.update {
      it.copy(
        bytesIn = it.bytesIn + bytesInDelta,
        bytesOut = it.bytesOut + bytesOutDelta,
      )
    }
  }
}
