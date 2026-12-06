package com.example.firstandroidapp.data

data class ParsedOvpnConfig(
  val remoteHost: String,
  val remotePort: Int,
  val protocol: String,
  val cipher: String,
  val authDigest: String,
  val keyDirection: Int?,
  val requiresAuth: Boolean,
  val caPem: String?,
  val certPem: String?,
  val keyPem: String?,
  val tlsAuthKey: String?,
  val tlsCryptKey: String?,
  val rawContent: String,
)

object OvpnParser {
  private val inlineTags = setOf("ca", "cert", "key", "tls-auth", "tls-crypt")

  fun parse(rawContent: String): Result<ParsedOvpnConfig> {
    if (rawContent.isBlank()) {
      return Result.failure(IllegalArgumentException("Config file is empty"))
    }

    var remoteHost = ""
    var remotePort: Int? = null
    var standalonePort: Int? = null
    var remoteProto: String? = null
    var standaloneProto: String? = null
    var cipher: String? = null
    var dataCiphers: String? = null
    var authDigest = "SHA256"
    var keyDirection: Int? = null
    var requiresAuth = false

    val blocks = mutableMapOf<String, StringBuilder>()
    var activeTag: String? = null

    val lines = rawContent.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    for (rawLine in lines) {
      val trimmed = rawLine.trim()
      if (activeTag != null) {
        if (trimmed.equals("</$activeTag>", ignoreCase = true)) {
          activeTag = null
        } else {
          blocks.getOrPut(activeTag) { StringBuilder() }.append(rawLine).append('\n')
        }
        continue
      }

      if (trimmed.startsWith("<") && trimmed.endsWith(">") && !trimmed.startsWith("</")) {
        val tagName = trimmed.substring(1, trimmed.length - 1).trim().lowercase()
        if (tagName in inlineTags) {
          activeTag = tagName
          blocks.getOrPut(tagName) { StringBuilder() }
          continue
        }
      }

      if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
        continue
      }

      val cleanLine = stripInlineComment(trimmed)
      if (cleanLine.isEmpty()) continue
      val tokens = cleanLine.split(Regex("\\s+")).filter { it.isNotEmpty() }
      if (tokens.isEmpty()) continue

      when (tokens[0].lowercase()) {
        "remote" -> {
          if (tokens.size >= 2 && remoteHost.isEmpty()) {
            remoteHost = tokens[1]
            if (tokens.size >= 3) {
              remotePort = tokens[2].toIntOrNull()
            }
            if (tokens.size >= 4) {
              remoteProto = normalizeProto(tokens[3])
            }
          }
        }
        "port" -> {
          if (tokens.size >= 2) {
            standalonePort = tokens[1].toIntOrNull()
          }
        }
        "proto" -> {
          if (tokens.size >= 2) {
            standaloneProto = normalizeProto(tokens[1])
          }
        }
        "cipher" -> {
          if (tokens.size >= 2) {
            cipher = tokens[1].uppercase()
          }
        }
        "data-ciphers" -> {
          if (tokens.size >= 2) {
            dataCiphers = tokens[1].split(':').firstOrNull()?.trim()?.uppercase()
          }
        }
        "auth" -> {
          if (tokens.size >= 2) {
            authDigest = tokens[1].uppercase()
          }
        }
        "key-direction" -> {
          if (tokens.size >= 2) {
            keyDirection = tokens[1].toIntOrNull()
          }
        }
        "tls-auth" -> {
          if (tokens.size >= 3 && keyDirection == null) {
            keyDirection = tokens[2].toIntOrNull()
          }
        }
        "auth-user-pass" -> {
          requiresAuth = true
        }
      }
    }

    if (remoteHost.isBlank()) {
      return Result.failure(IllegalArgumentException("No valid 'remote' directive found in .ovpn config"))
    }

    val resolvedProto = remoteProto ?: standaloneProto ?: "udp"
    val resolvedPort = remotePort ?: standalonePort ?: if (resolvedProto == "tcp") 443 else 1194
    val resolvedCipher = dataCiphers?.takeIf { it.isNotBlank() } ?: cipher ?: "AES-256-GCM"

    return Result.success(
      ParsedOvpnConfig(
        remoteHost = remoteHost,
        remotePort = resolvedPort,
        protocol = resolvedProto,
        cipher = resolvedCipher,
        authDigest = authDigest,
        keyDirection = keyDirection,
        requiresAuth = requiresAuth,
        caPem = blocks["ca"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
        certPem = blocks["cert"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
        keyPem = blocks["key"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
        tlsAuthKey = blocks["tls-auth"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
        tlsCryptKey = blocks["tls-crypt"]?.toString()?.trim()?.takeIf { it.isNotEmpty() },
        rawContent = rawContent,
      )
    )
  }

  private fun stripInlineComment(line: String): String {
    var inQuotes = false
    for (i in line.indices) {
      val c = line[i]
      if (c == '"') {
        inQuotes = !inQuotes
      } else if (!inQuotes && (c == '#' || c == ';')) {
        return line.substring(0, i).trim()
      }
    }
    return line
  }

  private fun normalizeProto(raw: String): String {
    val lower = raw.lowercase()
    return when {
      lower.startsWith("tcp") -> "tcp"
      else -> "udp"
    }
  }
}
