package com.buct.one.data.session

import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 隐私安全的诊断日志环形缓冲区（仅依赖 java.*，可被 sync/source/store 使用）。
 *
 * - 内存保存最近 400 条事件；可选持久化到 filesDir 下的普通文件（上限 64KB）；
 * - 所有写入内容都会经过 [redact] 脱敏：注册的敏感值、Cookie/Token/密码等键值、8-12 位独立数字；
 * - 不记录、不持久化、不打印任何学号/姓名/密码/Cookie/Token 原文。
 */
object DiagnosticLog {

    private const val MAX_EVENTS = 400
    private const val MAX_FILE_BYTES = 64 * 1024
    private const val MAX_MESSAGE_CHARS = 2000
    private const val REDACTED = "<REDACTED>"
    private const val NUM = "<NUM>"

    private const val SENSITIVE_KEYS =
        "Cookie|Set-Cookie|Authorization|JSESSIONID|CASTGC|SESSION|iPlanetDirectoryPro|MOD_AUTH_CAS|" +
            "ticket|token|access_token|password|passwd|pwd|username|stuid|xh|xm|name|route"

    private val HEADER_REGEX = Regex(
        """(?i)\b(Cookie|Set-Cookie|Authorization)\s*[:=]\s*[^\r\n]+"""
    )
    private val KV_REGEX = Regex(
        """(?i)\b($SENSITIVE_KEYS)\b(\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s&;,\r\n]+)"""
    )
    private val STANDALONE_NUMBER_REGEX = Regex(
        """(?<![vV.\d])\b\d{8,12}\b(?!\s*ms)(?!\d)"""
    )
    private val LINE_REGEX = Regex(
        """^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) \[([IWE])] (.*?): (.*)$"""
    )

    private data class Event(
        val timestamp: String,
        val level: String,
        val tag: String,
        val message: String,
        val throwable: String? = null
    )

    private val lock = Any()
    private val sensitiveLock = Any()
    private val events = ArrayDeque<Event>()
    private val sensitiveValues = LinkedHashSet<String>()
    private var attachedFile: File? = null

    private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun registerSensitive(vararg values: String?) {
        synchronized(sensitiveLock) {
            for (value in values) {
                val trimmed = value?.trim().orEmpty()
                if (trimmed.length >= 2) {
                    sensitiveValues.add(trimmed)
                }
            }
        }
    }

    fun redact(raw: String): String {
        var text = raw
        val registered = synchronized(sensitiveLock) {
            sensitiveValues.sortedByDescending { it.length }
        }
        for (value in registered) {
            if (value.isEmpty()) continue
            text = Regex(Regex.escape(value), RegexOption.IGNORE_CASE).replace(text, REDACTED)
        }
        text = HEADER_REGEX.replace(text) { match ->
            "${match.groupValues[1]}: $REDACTED"
        }
        text = KV_REGEX.replace(text) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}$REDACTED"
        }
        text = STANDALONE_NUMBER_REGEX.replace(text, NUM)
        return text
    }

    fun redactUrl(rawUrl: String?): String {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme
            val host = uri.host
            if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
                return@runCatching fallbackUrl(trimmed)
            }
            val port = if (uri.port >= 0) ":${uri.port}" else ""
            val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: ""
            val base = "$scheme://$host$port$path"
            val query = uri.rawQuery
            if (query.isNullOrBlank()) {
                base
            } else {
                val names = query.split('&').mapNotNull { part ->
                    part.substringBefore('=').takeIf { it.isNotBlank() }
                }
                if (names.isEmpty()) base else base + "?" + names.joinToString("&") { "$it=$REDACTED" }
            }
        }.getOrElse { fallbackUrl(trimmed) }
    }

    private fun fallbackUrl(trimmed: String): String {
        val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
        return redact(withoutQuery)
    }

    fun formatThrowable(t: Throwable?): String {
        if (t == null) return ""
        val sb = StringBuilder()
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth < 3) {
            if (depth > 0) sb.append(" <- cause ")
            sb.append(current.javaClass.name)
            val message = current.message?.takeIf { it.isNotBlank() }
            if (message != null) {
                sb.append(": ").append(redact(message).take(300))
            }
            if (depth == 0) {
                val frames = current.stackTrace
                    .filter { it.className.startsWith("com.buct.") }
                    .map { "${it.className}.${it.methodName}" }
                    .distinct()
                    .take(4)
                if (frames.isNotEmpty()) {
                    sb.append(" @ ").append(frames.joinToString(", "))
                }
            }
            current = current.cause
            depth++
        }
        return sb.toString()
    }

    fun i(tag: String, msg: String) {
        add("I", tag, msg, null)
    }

    fun w(tag: String, msg: String, error: Throwable? = null) {
        add("W", tag, msg, error)
    }

    fun e(tag: String, msg: String, error: Throwable? = null) {
        add("E", tag, msg, error)
    }

    private fun add(level: String, tag: String, message: String, error: Throwable?) {
        val safeTag = redact(tag.trim().ifEmpty { "App" }).replace('\n', ' ').replace('\r', ' ').take(64)
        val safeMessage = redact(message).replace('\n', ' ').replace('\r', ' ').take(MAX_MESSAGE_CHARS)
        val safeThrowable = error?.let {
            formatThrowable(it).replace('\n', ' ').replace('\r', ' ').take(MAX_MESSAGE_CHARS)
        }?.takeIf { it.isNotBlank() }
        val timestamp = timeFormat.get()?.format(Date()) ?: ""
        synchronized(lock) {
            events.addLast(Event(timestamp, level, safeTag, safeMessage, safeThrowable))
            while (events.size > MAX_EVENTS) events.removeFirst()
            persistLocked()
        }
    }

    /**
     * 绑定诊断日志文件（如 filesDir/diagnostics/events.log），首次绑定时加载已有文件尾部。
     * 该文件不是 SharedPreferences / vault，仅保存已脱敏事件。
     */
    fun attachLogFile(file: File) {
        val target = file.absoluteFile
        synchronized(lock) {
            if (attachedFile?.absolutePath == target.absolutePath) return
            val loaded = runCatching {
                target.parentFile?.mkdirs()
                if (!target.exists() || target.length() <= 0L) return@runCatching emptyList<Event>()
                val bytes = target.readBytes()
                val tail = if (bytes.size > MAX_FILE_BYTES) {
                    bytes.copyOfRange(bytes.size - MAX_FILE_BYTES, bytes.size)
                } else {
                    bytes
                }
                var text = String(tail, Charsets.UTF_8)
                if (bytes.size > MAX_FILE_BYTES) {
                    val firstNewline = text.indexOf('\n')
                    if (firstNewline >= 0) text = text.substring(firstNewline + 1)
                }
                text.split('\n')
                    .asSequence()
                    .filter { it.isNotBlank() }
                    .mapNotNull { parseEvent(it) }
                    .toList()
                    .takeLast(MAX_EVENTS)
            }.getOrDefault(emptyList())
            if (loaded.isNotEmpty()) {
                val current = events.toList()
                events.clear()
                loaded.forEach { events.addLast(it) }
                current.forEach { events.addLast(it) }
                while (events.size > MAX_EVENTS) events.removeFirst()
            }
            attachedFile = target
            persistLocked()
        }
    }

    private fun parseEvent(line: String): Event? {
        val match = LINE_REGEX.matchEntire(line) ?: return null
        return Event(
            timestamp = match.groupValues[1],
            level = match.groupValues[2],
            tag = match.groupValues[3],
            message = match.groupValues[4]
        )
    }

    private fun formatEvent(event: Event): String {
        val base = "${event.timestamp} [${event.level}] ${event.tag}: ${event.message}"
        return if (event.throwable.isNullOrBlank()) base else "$base | ${event.throwable}"
    }

    private fun persistLocked() {
        val file = attachedFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            var bytes = events.joinToString("\n") { formatEvent(it) }.toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_FILE_BYTES) {
                bytes = bytes.copyOfRange(bytes.size - MAX_FILE_BYTES, bytes.size)
                val firstNewline = bytes.indexOf('\n'.code.toByte())
                if (firstNewline >= 0 && firstNewline < bytes.size - 1) {
                    bytes = bytes.copyOfRange(firstNewline + 1, bytes.size)
                }
            }
            FileOutputStream(file, false).use { it.write(bytes) }
        }
    }

    fun snapshotText(): String = synchronized(lock) {
        if (events.isEmpty()) "" else events.joinToString("\n") { formatEvent(it) }
    }

    fun eventCount(): Int = synchronized(lock) { events.size }

    fun clear() {
        synchronized(lock) {
            events.clear()
            persistLocked()
        }
    }
}
