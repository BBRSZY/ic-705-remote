package com.ic705.app.edition

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter

/**
 * 执法仪 Root sysfs 读写抽象，方便单测注入假实现验证逻辑而不依赖真机 su。
 */
interface RootShellExecutor {
    fun writeSysfs(path: String, value: String): Boolean
    fun readSysfs(path: String): String?
    fun writeMultiple(commands: List<Pair<String, String>>): Boolean
    fun execCommand(command: String): String? = null
    fun close()
}

/**
 * 复用常驻 `su` 进程写 sysfs，避免高频切灯频繁 fork `su` 造成延迟或性能波动。
 * 读 sysfs 使用单次 `su -c cat` 并带 1500 ms 超时保护，失败明确返回 null / false。
 */
class PersistentSuRootShellExecutor(
    private val suBinary: String = "su",
    private val readTimeoutMs: Long = 1_500L
) : RootShellExecutor {

    private val writeLock = Any()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    override fun writeSysfs(path: String, value: String): Boolean =
        writeMultiple(listOf(path to value))

    override fun writeMultiple(commands: List<Pair<String, String>>): Boolean {
        if (commands.isEmpty()) return true
        return synchronized(writeLock) {
            try {
                val (w, r) = ensureSessionLocked() ?: return@synchronized false
                val marker = "__IC705_OK__"
                val sb = StringBuilder()
                for ((path, value) in commands) {
                    val safePath = shellQuote(path)
                    val safeVal = shellQuote(value)
                    sb.append("printf '%s' ").append(safeVal).append(" > ").append(safePath).append(" && ")
                }
                sb.append("echo ").append(marker).append(" || echo __IC705_ERR__\n")
                w.write(sb.toString())
                w.flush()

                var result = false
                while (true) {
                    val line = r.readLine()
                    if (line == null) {
                        closeSessionLocked()
                        break
                    }
                    if (line.contains(marker)) {
                        result = true
                        break
                    }
                    if (line.contains("__IC705_ERR__")) {
                        break
                    }
                }
                result
            } catch (_: Throwable) {
                closeSessionLocked()
                false
            }
        }
    }

    override fun readSysfs(path: String): String? =
        execCommand("cat ${shellQuote(path)}")

    override fun execCommand(command: String): String? {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(suBinary, "-c", command)
                .redirectErrorStream(true)
                .start()
            val startedProc = proc
            var output: String? = null
            var exitCode = -1
            val readerThread = Thread {
                try {
                    output = BufferedReader(InputStreamReader(startedProc.inputStream)).use {
                        it.readText().trim()
                    }
                    exitCode = startedProc.waitFor()
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            readerThread.join(readTimeoutMs)
            if (readerThread.isAlive) {
                startedProc.destroy()
                return null
            }
            if (exitCode != 0) return null
            output
        } catch (_: Throwable) {
            proc?.destroy()
            null
        }
    }

    override fun close() {
        synchronized(writeLock) {
            closeSessionLocked()
        }
    }

    private fun ensureSessionLocked(): Pair<BufferedWriter, BufferedReader>? {
        val current = process
        val curW = writer
        val curR = reader
        if (current != null && curW != null && curR != null && isAlive(current)) {
            return curW to curR
        }
        closeSessionLocked()
        return try {
            val started = ProcessBuilder(suBinary)
                .redirectErrorStream(true)
                .start()
            val w = BufferedWriter(OutputStreamWriter(started.outputStream))
            val r = BufferedReader(InputStreamReader(started.inputStream))
            process = started
            writer = w
            reader = r
            w to r
        } catch (_: Throwable) {
            closeSessionLocked()
            null
        }
    }

    private fun isAlive(p: Process): Boolean = try {
        p.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    private fun closeSessionLocked() {
        try {
            writer?.close()
        } catch (_: Throwable) {
        }
        try {
            reader?.close()
        } catch (_: Throwable) {
        }
        try {
            process?.destroy()
        } catch (_: Throwable) {
        }
        writer = null
        reader = null
        process = null
    }

    private fun shellQuote(raw: String): String =
        "'" + raw.replace("'", "'\"'\"'") + "'"
}
