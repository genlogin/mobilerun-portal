package com.mobilerun.portal.update

import android.util.Log

object RootShell {
    private const val TAG = "GenAgent/Root"

    data class Result(val exitCode: Int, val stdout: String, val stderr: String) {
        val isSuccess get() = exitCode == 0
    }

    fun exec(cmd: String): Result = try {
        val process = ProcessBuilder("su", "-c", cmd).start()
        process.outputStream.close()
        var err = ""
        val errThread = Thread { err = process.errorStream.bufferedReader().readText() }
        errThread.start()
        val out = process.inputStream.bufferedReader().readText()
        errThread.join()
        val code = process.waitFor()
        if (code != 0) Log.w(TAG, "exit=$code cmd=$cmd err=$err")
        Result(code, out, err)
    } catch (t: Throwable) {
        Log.e(TAG, "exec failed: $cmd", t)
        Result(-1, "", t.message ?: "no su binary")
    }

    fun isRooted(): Boolean = exec("id -u").stdout.trim() == "0"

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
