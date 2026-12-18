package com.dsa.nativeapp

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import java.io.File

object TermuxBridge {

    private const val TERMUX_PACKAGE = "com.termux"
    private const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"

    private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_NAME = "com.termux.RUN_COMMAND_SESSION_NAME"
    private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"

    private const val TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    fun isInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun outputDir(context: Context): File {
        return File(context.getExternalFilesDir(null), "bridge").apply { mkdirs() }
    }

    fun clearOutput(context: Context) {
        outputDir(context).listFiles()?.forEach { it.delete() }
    }

    fun run(
        context: Context,
        command: String,
        workdir: String = TERMUX_HOME,
        background: Boolean = true
    ): Boolean {
        clearOutput(context)

        val outDir = outputDir(context).absolutePath
        val wrapped = """
            mkdir -p "$outDir"
            {
            $command
            } > "$outDir/last.log" 2>&1
            code=${'$'}?
            echo "${'$'}code" > "$outDir/exit_code"
            if command -v termux-notification >/dev/null 2>&1; then
              if [ "${'$'}code" -eq 0 ]; then
                termux-notification --title "DSA Bridge" --content "명령 완료 (exit 0)" --priority low
              else
                termux-notification --title "DSA Bridge" --content "명령 실패 (exit ${'$'}code)" --priority high
              fi
            fi
            exit "${'$'}code"
        """.trimIndent()

        val intent = Intent().apply {
            setClassName(TERMUX_PACKAGE, RUN_COMMAND_SERVICE)
            action = ACTION_RUN_COMMAND
            putExtra(EXTRA_PATH, TERMUX_BASH)
            putExtra(EXTRA_ARGUMENTS, arrayOf("-lc", wrapped))
            putExtra(EXTRA_WORKDIR, workdir)
            putExtra(EXTRA_BACKGROUND, background)
            putExtra(EXTRA_SESSION_NAME, "dsa-native")
            putExtra(EXTRA_COMMAND_LABEL, "DSA Native")
        }

        return try {
            context.startService(intent)
            true
        } catch (e: Exception) {
            android.util.Log.e("DsaNative", "Termux RUN_COMMAND failed", e)
            false
        }
    }

    /** 명령이 실제로 시작됐는지(last.log 생성 여부). */
    fun outputStarted(context: Context): Boolean =
        File(outputDir(context), "last.log").exists()

    fun readOutput(context: Context): String {
        val file = File(outputDir(context), "last.log")
        return if (file.exists()) file.readText() else ""
    }

    fun readExitCode(context: Context): Int? {
        val file = File(outputDir(context), "exit_code")
        if (!file.exists()) return null
        return file.readText().trim().toIntOrNull()
    }
}
