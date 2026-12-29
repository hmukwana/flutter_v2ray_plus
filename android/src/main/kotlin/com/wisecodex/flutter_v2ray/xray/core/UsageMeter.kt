package com.wisecodex.flutter_v2ray.xray.core

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object UsageMeter {
    private const val TAG = "FlarisUsageMeter"
    private const val FILE_NAME = "usage_meter.json"
    private const val SYNC_INTERVAL_MS = 10_000L
    private val SYNC_URLS = listOf(
        "https://vpn-mirror.flarislabs.com/usage/sync",
        "https://vpn-bootstrap-mirror.vercel.app/usage/sync"
    )

    private var installId: String? = null
    private var totalBytes: Long = 0L
    private var lastSessionBytes: Long = 0L
    private var lastSyncAttemptMs: Long = 0L
    private var lastSyncedBytes: Long = -1L
    private var loadedFrom: String? = null
    private var syncing = false

    @Synchronized
    private fun load(context: Context) {
        val file = File(context.filesDir, FILE_NAME)
        val path = file.absolutePath
        if (loadedFrom == path) return
        if (file.exists()) {
            runCatching {
                val json = JSONObject(file.readText())
                val savedId = json.optString("install_id")
                if (savedId.length >= 8) installId = savedId
                totalBytes = json.optLong("total_bytes", 0L).coerceAtLeast(0L)
            }.onFailure {
                Log.w(TAG, "Could not read usage meter file", it)
            }
        }
        if (installId.isNullOrEmpty()) installId = UUID.randomUUID().toString()
        loadedFrom = path
        saveLocked(context)
    }

    @Synchronized
    private fun saveLocked(context: Context) {
        runCatching {
            val dir = context.filesDir
            val tmp = File(dir, "$FILE_NAME.tmp")
            val target = File(dir, FILE_NAME)
            tmp.writeText(
                JSONObject()
                    .put("install_id", installId)
                    .put("total_bytes", totalBytes)
                    .toString()
            )
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "Could not save usage meter file", it)
        }
    }

    @Synchronized
    fun resetSession(context: Context) {
        load(context)
        lastSessionBytes = 0L
    }

    @Synchronized
    fun recordSessionTotals(context: Context, uploadBytes: Long, downloadBytes: Long) {
        load(context)
        val sessionTotal =
            uploadBytes.coerceAtLeast(0L) + downloadBytes.coerceAtLeast(0L)
        if (sessionTotal > lastSessionBytes) {
            val delta = sessionTotal - lastSessionBytes
            lastSessionBytes = sessionTotal
            totalBytes += delta
            saveLocked(context)
        }
        maybeSyncLocked(context)
    }

    private fun maybeSyncLocked(context: Context) {
        if (syncing) return
        val id = installId ?: return
        val snapshotTotal = totalBytes
        if (snapshotTotal <= 0L) return
        if (snapshotTotal == lastSyncedBytes && lastSyncedBytes >= 0) return
        val now = System.currentTimeMillis()
        if (now - lastSyncAttemptMs < SYNC_INTERVAL_MS) return
        lastSyncAttemptMs = now
        syncing = true
        Thread {
            try {
                if (syncSnapshot(id, snapshotTotal, 3000)) {
                    synchronized(this) {
                        lastSyncedBytes = snapshotTotal
                    }
                }
            } finally {
                synchronized(this) {
                    syncing = false
                }
            }
        }.start()
    }

    fun flush(context: Context) {
        var id: String? = null
        var snapshotTotal = 0L
        synchronized(this) {
            load(context)
            val currentId = installId ?: return
            val total = totalBytes
            if (total <= 0L) return
            if (total == lastSyncedBytes && lastSyncedBytes >= 0) return
            saveLocked(context)
            id = currentId
            snapshotTotal = total
        }
        val targetId = id ?: return
        var success = false
        val worker = Thread {
            success = syncSnapshot(targetId, snapshotTotal, 1200)
        }
        worker.start()
        runCatching { worker.join(2600) }
        if (success) {
            synchronized(this) {
                lastSyncedBytes = snapshotTotal
                lastSyncAttemptMs = System.currentTimeMillis()
            }
        }
    }

    private fun syncSnapshot(id: String, total: Long, timeoutMs: Int): Boolean {
        val payload = JSONObject()
            .put("install_id", id)
            .put("total_bytes", total)
            .toString()
            .toByteArray(Charsets.UTF_8)
        for (url in SYNC_URLS) {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                connection.outputStream.use { it.write(payload) }
                val code = connection.responseCode
                if (code in 200..299) return true
            } catch (e: Exception) {
                Log.w(TAG, "Usage sync failed for $url", e)
            } finally {
                runCatching { connection?.disconnect() }
            }
        }
        return false
    }

    fun readState(context: Context): Map<String, Any> {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return emptyMap()
        return runCatching {
            val json = JSONObject(file.readText())
            val id = json.optString("install_id")
            val total = json.optLong("total_bytes", 0L).coerceAtLeast(0L)
            if (id.length < 8) emptyMap()
            else mapOf("install_id" to id, "total_bytes" to total)
        }.getOrDefault(emptyMap())
    }
}
