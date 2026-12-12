package suwayomi.tachidesk.server

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit

/** Starts FlareSolverr on demand for local Cloudflare bypass requests. */
object FlareSolverrProcessManager {
    private const val STARTUP_TIMEOUT_SECONDS = 60L
    private const val POLL_INTERVAL_MILLIS = 500L
    private const val PROBE_TIMEOUT_MILLIS = 1_000

    @Volatile
    private var process: Process? = null

    @Synchronized
    fun ensureAvailable() {
        if (!serverConfig.flareSolverrAutoStartEnabled.value) return

        val endpoint = serverConfig.flareSolverrUrl.value.removeSuffix("/")
        if (isAvailable(endpoint)) return

        val uri =
            try {
                URI(endpoint)
            } catch (e: Exception) {
                throw IOException("Invalid FlareSolverr URL: $endpoint", e)
            }

        val host = uri.host?.lowercase()
        if (host !in setOf("localhost", "127.0.0.1", "::1")) {
            throw IOException("Automatic startup only supports a local FlareSolverr URL: $endpoint")
        }

        val executablePath = serverConfig.flareSolverrExecutablePath.value
        if (executablePath.isBlank()) {
            throw IOException("FlareSolverr is not running. Set its executable path in Cloudflare settings.")
        }

        val executable = File(executablePath)
        if (!executable.isFile) {
            throw IOException("FlareSolverr executable was not found: $executablePath")
        }

        if (process?.isAlive != true) {
            process =
                try {
                    ProcessBuilder(executable.absolutePath)
                        .directory(executable.parentFile)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                } catch (e: Exception) {
                    throw IOException("Could not start FlareSolverr: $executablePath", e)
                }
        }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(STARTUP_TIMEOUT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (isAvailable(endpoint)) return

            val child = process
            if (child?.isAlive == false) {
                val code = child.exitValue()
                process = null
                throw IOException("FlareSolverr exited during startup (exit code $code).")
            }

            try {
                Thread.sleep(POLL_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while waiting for FlareSolverr to start.", e)
            }
        }

        throw IOException(
            "FlareSolverr did not become available at $endpoint within $STARTUP_TIMEOUT_SECONDS seconds.",
        )
    }

    private fun isAvailable(endpoint: String): Boolean {
        val connection =
            try {
                URL("$endpoint/").openConnection() as HttpURLConnection
            } catch (_: Exception) {
                return false
            }

        return try {
            connection.requestMethod = "GET"
            connection.connectTimeout = PROBE_TIMEOUT_MILLIS
            connection.readTimeout = PROBE_TIMEOUT_MILLIS
            connection.connect()
            connection.responseCode in 200..499
        } catch (_: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }
}
