package com.example.firstandroidapp.ui.logs

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.firstandroidapp.R
import com.example.firstandroidapp.data.LogEntry
import com.example.firstandroidapp.data.LogLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun LogsScreen(
  logs: List<LogEntry>,
  onClearLogs: () -> Unit,
  onExportLogsText: () -> String,
  onCopied: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var autoScroll by remember { mutableStateOf(true) }
  val listState = rememberLazyListState()
  @Suppress("DEPRECATION")
  val clipboardManager = LocalClipboardManager.current
  val timeFormatter = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

  LaunchedEffect(logs.size, autoScroll) {
    if (autoScroll && logs.isNotEmpty()) {
      listState.animateScrollToItem(logs.lastIndex)
    }
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      FilterChip(
        selected = autoScroll,
        onClick = { autoScroll = !autoScroll },
        label = { Text("Auto-scroll") },
      )
      Spacer(Modifier.weight(1f))
      OutlinedButton(
        onClick = {
          clipboardManager.setText(AnnotatedString(onExportLogsText()))
          onCopied()
        },
        enabled = logs.isNotEmpty(),
      ) {
        Icon(
          painter = painterResource(R.drawable.ic_copy),
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text("Copy")
      }
      OutlinedButton(
        onClick = onClearLogs,
        enabled = logs.isNotEmpty(),
      ) {
        Icon(
          painter = painterResource(R.drawable.ic_clear),
          contentDescription = null,
          modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text("Clear")
      }
    }

    Box(
      modifier = Modifier
        .fillMaxWidth()
        .weight(1f)
        .background(Color(0xFF101318), RoundedCornerShape(12.dp))
        .padding(12.dp),
    ) {
      if (logs.isEmpty()) {
        Text(
          text = "No log entries yet.",
          color = Color(0xFF9AA4B2),
          fontFamily = FontFamily.Monospace,
          fontSize = 12.sp,
          modifier = Modifier.align(Alignment.Center),
        )
      } else {
        LazyColumn(
          state = listState,
          verticalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.fillMaxSize(),
        ) {
          items(logs, key = { it.id }) { entry ->
            val levelColor = when (entry.level) {
              LogLevel.DEBUG -> Color(0xFF8B949E)
              LogLevel.INFO -> Color(0xFF79C0FF)
              LogLevel.WARN -> Color(0xFFE3B341)
              LogLevel.ERROR -> Color(0xFFFF7B72)
            }
            val ts = timeFormatter.format(Date(entry.timestamp))
            Text(
              text = "[$ts] ${entry.level.name.first()} [${entry.tag}] ${entry.message}",
              color = levelColor,
              fontFamily = FontFamily.Monospace,
              fontSize = 12.sp,
              lineHeight = 16.sp,
            )
          }
        }
      }
    }
  }
}
