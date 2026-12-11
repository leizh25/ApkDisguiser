package me.leizh25.apkdisguiser

import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal object RootPackages {
    fun available(): Boolean = runCatching { run("id -u").trim() == "0" }.getOrDefault(false)

    fun install(apk: File) {
        checkSuccess(run("pm install --user $user -S ${apk.length()}", apk))
    }

    fun uninstall(id: String) {
        require(packagePattern.matches(id))
        checkSuccess(run("pm uninstall --user $user $id"))
    }

    fun uninstallAsShell(id: String, userId: Int) {
        require(packagePattern.matches(id))
        checkSuccess(run(listOf("/system/bin/pm", "uninstall", "--user", userId.toString(), id)))
    }

    fun installAsShell(apk: InputStream, size: Long, userId: Int) {
        // 仅传入 APK 大小即可从标准输入读取，兼容拒绝末尾 "-" 参数的系统。
        checkSuccess(run(
            listOf("/system/bin/pm", "install", "--user", userId.toString(), "-S", size.toString()),
            stream = apk
        ))
    }

    private val user get() = Process.myUid() / 100000

    private fun checkSuccess(output: String) {
        check(output.lineSequence().any { it.trim() == "Success" }) {
            output.trim().take(200).ifEmpty { "系统未确认操作成功" }
        }
    }

    private fun run(command: String, input: File? = null): String =
        run(listOf("su", "-c", command), input)

    private fun run(command: List<String>, input: File? = null, stream: InputStream? = null): String {
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        if (input != null) builder.redirectInput(input)
        val process = builder.start()
        try {
            val writer = stream?.let { apk ->
                FutureTask {
                    process.outputStream.use { apk.copyTo(it) }
                }.also { task ->
                    Thread(task, "APK installer input").apply { isDaemon = true }.start()
                }
            }
            if (input == null && writer == null) process.outputStream.close()
            check(waitForExit(process)) { "应用管理操作超时" }
            if (process.exitValue() == 0) writer?.get()
            return process.inputStream.bufferedReader().use { it.readText() }
        } finally {
            process.destroy()
        }
    }

    private fun waitForExit(process: java.lang.Process): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return process.waitFor(90, TimeUnit.SECONDS)
        val deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(90)
        do {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(100)
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }
}
