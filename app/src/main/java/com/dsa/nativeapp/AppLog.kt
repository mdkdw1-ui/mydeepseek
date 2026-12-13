package com.dsa.nativeapp

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 간단한 앱 로그. 화면 상태줄과 주요 동작을 시간과 함께 기록하고
 * 외부 파일 폴더 logs/app.log에 남겨 앱을 껐다 켜도 볼 수 있습니다.
 */
object AppLog {

    private const val MAX_LINES = 2000
    private const val MAX_FILE_BYTES = 512 * 1024

    private var logFile: File? = null
    private val lines = ArrayDeque<String>()
    private var lastNormalized = ""

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Synchronized
    fun init(context: Context) {
        if (logFile != null) return
        val dir = File(context.getExternalFilesDir(null), "logs").apply { mkdirs() }
        val file = File(dir, "app.log")
        logFile = file
        try {
            if (file.exists()) {
                lines.addAll(file.readLines().takeLast(MAX_LINES))
            }
        } catch (e: Exception) {
            // 이전 로그를 못 읽어도 새 기록은 계속합니다.
        }
        log("앱 시작 · ${dateFormat.format(Date())}")
    }

    @Synchronized
    fun log(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        try {
            logFile?.appendText(line + "\n")
            trimFileIfNeeded()
        } catch (e: Exception) {
            // 로그 기록 실패가 앱 동작을 막으면 안 됩니다.
        }
    }

    /** 상태줄 메시지용. 숫자만 바뀌는 반복 메시지는 한 번만 기록합니다. */
    @Synchronized
    fun logStatus(message: String) {
        val normalized = message.replace(Regex("\\d+"), "#")
        if (normalized == lastNormalized) return
        lastNormalized = normalized
        log(message)
    }

    @Synchronized
    fun text(): String = lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
        lastNormalized = ""
        try {
            logFile?.writeText("")
        } catch (e: Exception) {
            // 무시
        }
        log("로그 지움")
    }

    fun filePath(): String = logFile?.absolutePath ?: ""

    private fun trimFileIfNeeded() {
        val file = logFile ?: return
        if (file.length() > MAX_FILE_BYTES) {
            file.writeText(lines.joinToString("\n") + "\n")
        }
    }
}
