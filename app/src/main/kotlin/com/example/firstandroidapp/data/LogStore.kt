package com.example.firstandroidapp.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object LogStore {
  private const val MAX_ENTRIES = 1000
  private val idGen = AtomicLong(1L)
  private val lock = Any()
  private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES)

  private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
  val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

  fun d(tag: String, message: String) = append(LogLevel.DEBUG, tag, message)

  fun i(tag: String, message: String) = append(LogLevel.INFO, tag, message)

  fun w(tag: String, message: String) = append(LogLevel.WARN, tag, message)

  fun e(tag: String, message: String) = append(LogLevel.ERROR, tag, message)

  fun append(level: LogLevel, tag: String, message: String) {
    val entry = LogEntry(
      id = idGen.getAndIncrement(),
      timestamp = System.currentTimeMillis(),
      level = level,
      tag = tag,
      message = message,
    )
    synchronized(lock) {
      if (buffer.size >= MAX_ENTRIES) {
        buffer.removeFirst()
      }
      buffer.addLast(entry)
      _logs.value = buffer.toList()
    }
  }

  fun clear() {
    synchronized(lock) {
      buffer.clear()
      _logs.value = emptyList()
    }
  }

  fun exportText(): String {
    val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    val snapshot = synchronized(lock) { buffer.toList() }
    return snapshot.joinToString("\n") { entry ->
      val time = formatter.format(Date(entry.timestamp))
      "[$time] ${entry.level.name.padEnd(5)} [${entry.tag}] ${entry.message}"
    }
  }
}
