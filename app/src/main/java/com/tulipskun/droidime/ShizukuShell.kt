package com.tulipskun.droidime

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// Apps cannot exec() binaries from their own data directory: SELinux labels those files
// app_data_file and denies execute even with mode 755. The tunnel already requires Shizuku, so
// run its binary through Shizuku's shell from /data/local/tmp, where execution is permitted.
internal object ShizukuShell {
    data class Result(val exitCode: Int, val output: String)

    fun available(): Boolean = try {
        Shizuku.pingBinder() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun newProcess(command: String): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        )
        method.isAccessible = true
        return try {
            method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
        } catch (error: java.lang.reflect.InvocationTargetException) {
            throw error.targetException ?: error
        }
    }

    fun execute(command: String, timeoutSeconds: Long = 30): Result {
        val process = newProcess(command)
        val output = ByteArrayOutputStream()
        val reader = Thread { process.inputStream.use { it.copyTo(output) } }
        reader.start()
        // Process.waitFor(timeout, unit) is the JDK's default implementation: it polls
        // exitValue(), and Shizuku's remote wrapper answers that with
        // IllegalArgumentException("process hasn't exited") while the command is simply
        // still running. That turned every successful shell command into a failure — the
        // installer could never copy cloudflared, so the tunnel never started at all.
        // The wait is done here instead, on the plain waitFor() Shizuku does implement.
        val exitCode = AtomicInteger(-1)
        val exited = CountDownLatch(1)
        val waiter = Thread {
            try {
                exitCode.set(process.waitFor())
            } catch (_: Throwable) {
                // A wrapper that cannot report the code is not a command that failed;
                // the status is unknown (-1) and the caller decides what that means.
            } finally {
                exited.countDown()
            }
        }
        waiter.start()
        if (!exited.await(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroy()
            reader.join(2_000L)
            waiter.join(2_000L)
            throw IllegalStateException("Shizuku command timed out")
        }
        reader.join(2_000L)
        return Result(exitCode.get(), output.toString(Charsets.UTF_8.name()).trim())
    }
}
