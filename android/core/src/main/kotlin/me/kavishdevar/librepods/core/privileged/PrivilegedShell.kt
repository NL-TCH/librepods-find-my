/*
    LibrePods - AirPods liberated from Apple's ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.
*/
package me.kavishdevar.librepods.core.privileged

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified privileged shell helper that ALWAYS prefers **Shizuku** (non-root shell UID 2000)
 * and only falls back to **Root (`su`)** when Shizuku is unavailable or not yet authorized.
 *
 * Strictly root-/Xposed-only features (SDP vendor spoof, Bluetooth LTK injection, ColorOS hooks,
 * AudioRecord hooks) remain bound to "Act as an Apple device" (`vendor_id_hook`) and do NOT use
 * this shell bridge.
 */
object PrivilegedShell {
    private const val TAG = "PrivilegedShell"
    private const val ROOT_CHECK_TTL_MS = 30_000L

    enum class Backend {
        SHIZUKU,
        ROOT_FALLBACK,
        NONE
    }

    data class Status(
        val shizukuRunning: Boolean = false,
        val shizukuAuthorized: Boolean = false,
        val rootAvailable: Boolean = false
    ) {
        val activeBackend: Backend
            get() = when {
                shizukuRunning && shizukuAuthorized -> Backend.SHIZUKU
                rootAvailable -> Backend.ROOT_FALLBACK
                else -> Backend.NONE
            }
    }

    data class Result(
        val exitCode: Int,
        val stdout: String,
        val backend: Backend
    ) {
        val isSuccess: Boolean get() = exitCode == 0 && backend != Backend.NONE
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val listenersRegistered = AtomicBoolean(false)

    @Volatile
    private var cachedRootAvailable: Boolean? = null

    @Volatile
    private var lastRootCheckElapsedMs: Long = 0L

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshStatus(checkRoot = false)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        refreshStatus(checkRoot = false)
    }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshStatus(checkRoot = false)
    }

    /** Registers sticky Shizuku binder/permission listeners once per process. */
    fun init() {
        if (!listenersRegistered.compareAndSet(false, true)) return
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }.onFailure {
            Log.w(TAG, "Failed to register Shizuku listeners: ${it.message}")
        }
        refreshStatus(checkRoot = false)
    }

    fun isShizukuRunning(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    fun hasShizukuPermission(): Boolean = try {
        isShizukuRunning() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    fun shouldShowShizukuRationale(): Boolean = try {
        isShizukuRunning() && Shizuku.shouldShowRequestPermissionRationale()
    } catch (_: Throwable) {
        false
    }

    fun requestShizukuPermission(requestCode: Int): Boolean = try {
        if (!isShizukuRunning()) {
            false
        } else {
            Shizuku.requestPermission(requestCode)
            true
        }
    } catch (t: Throwable) {
        Log.e(TAG, "requestShizukuPermission failed", t)
        false
    }

    /**
     * Checks whether `su` is available (cached for [ROOT_CHECK_TTL_MS] to avoid spawning `su`
     * repeatedly on non-root devices). Call off the main thread.
     */
    fun isRootAvailable(forceRefresh: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedRootAvailable
        if (!forceRefresh && cached != null && (now - lastRootCheckElapsedMs) < ROOT_CHECK_TTL_MS) {
            return cached
        }
        val available = try {
            val proc = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val finished = proc.waitFor(2_000L, TimeUnit.MILLISECONDS)
            val ok = finished && proc.exitValue() == 0
            if (!finished) proc.destroyForcibly()
            ok
        } catch (_: Throwable) {
            false
        }
        cachedRootAvailable = available
        lastRootCheckElapsedMs = now
        _status.value = _status.value.copy(rootAvailable = available)
        return available
    }

    fun refreshStatus(checkRoot: Boolean = false): Status {
        val running = isShizukuRunning()
        val authorized = running && try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        val root = if (checkRoot && !authorized) {
            isRootAvailable(forceRefresh = true)
        } else {
            cachedRootAvailable ?: _status.value.rootAvailable
        }
        val updated = Status(
            shizukuRunning = running,
            shizukuAuthorized = authorized,
            rootAvailable = root
        )
        _status.value = updated
        return updated
    }

    /**
     * Executes an argv command using **Shizuku first**, falling back to **Root (`su`)** only
     * when Shizuku is not running/authorized (or fails to spawn the process, or returns a
     * non-zero exit code when [fallbackOnNonZero] is true — e.g. for OEM signature permissions
     * that `shell` UID 2000 does not hold).
     */
    fun execArgs(
        argv: Array<String>,
        timeoutMs: Long = 5_000L,
        allowRootFallback: Boolean = true,
        fallbackOnNonZero: Boolean = false
    ): Result {
        var shizukuRes: Result? = null
        if (hasShizukuPermission()) {
            shizukuRes = execViaShizuku(argv, timeoutMs)
            if (shizukuRes != null && (shizukuRes.isSuccess || !fallbackOnNonZero)) {
                return shizukuRes
            }
        }
        if (allowRootFallback && isRootAvailable()) {
            val cmd = argv.joinToString(" ") { shellQuote(it) }
            val rootRes = execViaRoot(cmd, timeoutMs)
            if (rootRes != null) return rootRes
        }
        return shizukuRes ?: Result(exitCode = -1, stdout = "", backend = Backend.NONE)
    }

    /**
     * Executes a shell command string (`sh -c <command>`) using **Shizuku first**, falling back
     * to **Root (`su -c <command>`)** only when Shizuku is not running/authorized.
     */
    fun execShell(
        command: String,
        timeoutMs: Long = 5_000L,
        allowRootFallback: Boolean = true,
        fallbackOnNonZero: Boolean = false
    ): Result {
        var shizukuRes: Result? = null
        if (hasShizukuPermission()) {
            shizukuRes = execViaShizuku(arrayOf("sh", "-c", command), timeoutMs)
            if (shizukuRes != null && (shizukuRes.isSuccess || !fallbackOnNonZero)) {
                return shizukuRes
            }
        }
        if (allowRootFallback && isRootAvailable()) {
            val rootRes = execViaRoot(command, timeoutMs)
            if (rootRes != null) return rootRes
        }
        return shizukuRes ?: Result(exitCode = -1, stdout = "", backend = Backend.NONE)
    }

    /**
     * Grants a runtime/development permission (`pm grant`) via Shizuku first, Root as fallback.
     * Returns `true` if already granted or successfully granted.
     */
    fun grantPermission(
        context: Context,
        permission: String,
        allowRootFallback: Boolean = true
    ): Boolean {
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        val res = execArgs(
            argv = arrayOf("pm", "grant", context.packageName, permission),
            timeoutMs = 5_000L,
            allowRootFallback = allowRootFallback
        )
        if (res.isSuccess) {
            Log.i(TAG, "Granted $permission via ${res.backend}")
            return true
        }
        if (res.backend != Backend.NONE) {
            Log.w(TAG, "Failed to grant $permission via ${res.backend} (exit=${res.exitCode}): ${res.stdout.trim()}")
        }
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun execViaShizuku(argv: Array<String>, timeoutMs: Long): Result? {
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            method.isAccessible = true
            val process = method.invoke(null, argv, null, null) as? Process ?: return null
            readAndWait(process, timeoutMs, Backend.SHIZUKU)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku.newProcess failed (${argv.firstOrNull()}): ${t.message}")
            null
        }
    }

    private fun execViaRoot(command: String, timeoutMs: Long): Result? {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            readAndWait(process, timeoutMs, Backend.ROOT_FALLBACK)
        } catch (t: Throwable) {
            Log.w(TAG, "Root exec failed: ${t.message}")
            null
        }
    }

    private fun readAndWait(process: Process, timeoutMs: Long, backend: Backend): Result {
        val output = StringBuilder()
        val readerThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (output.isNotEmpty()) output.append('\n')
                        output.append(line)
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        // Use blocking 0-arg waitFor() on a helper thread instead of waitFor(timeout, unit) +
        // exitValue(): ShizukuRemoteProcess implements 0-arg waitFor() directly over Binder,
        // whereas waitFor(timeout, unit) + exitValue() throws "process hasn't exited".
        val exitCodeRef = java.util.concurrent.atomic.AtomicInteger(Int.MIN_VALUE)
        val waiterThread = Thread {
            try {
                exitCodeRef.set(process.waitFor())
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            waiterThread.join(timeoutMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val exitCode = exitCodeRef.get()
        if (exitCode == Int.MIN_VALUE) {
            runCatching { process.destroy() }
            runCatching { waiterThread.join(250L) }
            runCatching { readerThread.join(250L) }
            return Result(exitCode = -1, stdout = output.toString(), backend = backend)
        }
        runCatching { readerThread.join(500L) }
        Log.d(TAG, "exec via $backend exit=$exitCode outLen=${output.length}")
        return Result(exitCode = exitCode, stdout = output.toString(), backend = backend)
    }

    private fun shellQuote(arg: String): String {
        if (arg.isEmpty()) return "''"
        if (arg.all { it.isLetterOrDigit() || it in "@%_+=:,./-" }) return arg
        return "'${arg.replace("'", "'\"'\"'")}'"
    }
}
