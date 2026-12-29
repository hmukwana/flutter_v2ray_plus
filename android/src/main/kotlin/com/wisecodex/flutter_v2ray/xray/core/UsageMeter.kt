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
    private const val FIRESTORE_API_KEY = "AIzaSyCjpAIbuqBib3AC4-XUeMgCXMmaFZVIb9w"
    private const val FIRESTORE_URL =
        "https://firestore.googleapis.com/v1/projects/flaris-vpn/databases/(default)/documents/usage/%s?key=%s"
    private const val MIRROR_INTERVAL_MS = 15 * 60 * 1000L
    private const val MIRROR_DELTA_BYTES = 100L * 1024L * 1024L

    private var installId: String? = null
    private var totalBytes: Long = 0L
    private var lastSessionBytes: Long = 0L
    private var lastSyncAttemptMs: Long = 0L
    private var lastSyncedBytes: Long = -1L
    private var loadedFrom: String? = null
    private var syncing = false
    private var lastMirrorAttemptMs: Long = 0L
    private var lastMirrorBytes: Long = -1L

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
                if (syncSnapshot(id, snapshotTotal, 3000, false)) {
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
        Thread {
            if (syncSnapshot(targetId, snapshotTotal, 1200, true)) {
                synchronized(this) {
                    if (snapshotTotal > lastSyncedBytes) lastSyncedBytes = snapshotTotal
                    lastSyncAttemptMs = System.currentTimeMillis()
                }
            }
        }.start()
    }

    private fun postJson(url: String, payload: ByteArray, timeoutMs: Int, method: String): Int {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            connection.outputStream.use { it.write(payload) }
            return connection.responseCode
        } catch (e: Exception) {
            Log.w(TAG, "Usage sync failed for $url", e)
            return -1
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun firestoreStoredAtLeast(id: String, total: Long, timeoutMs: Int): Boolean {
        var connection: HttpURLConnection? = null
        try {
            val url = String.format(FIRESTORE_URL, id, FIRESTORE_API_KEY)
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            if (connection.responseCode != 200) return false
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val stored = JSONObject(body)
                .optJSONObject("fields")
                ?.optJSONObject("total_bytes")
                ?.optString("integerValue")
                ?.toLongOrNull() ?: return false
            return stored >= total
        } catch (_: Exception) {
            return false
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun syncFirestore(id: String, total: Long, timeoutMs: Int): Boolean {
        val url = String.format(FIRESTORE_URL, id, FIRESTORE_API_KEY)
        val body = JSONObject()
            .put(
                "fields",
                JSONObject()
                    .put("total_bytes", JSONObject().put("integerValue", total.toString()))
                    .put(
                        "updated_at",
                        JSONObject().put("integerValue", System.currentTimeMillis().toString())
                    )
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val code = postJson(url, body, timeoutMs, "PATCH")
        if (code in 200..299) return true
        if (code == 403) return firestoreStoredAtLeast(id, total, timeoutMs)
        return false
    }

    private fun mirrorAllowed(id: String, total: Long, force: Boolean): Boolean {
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (
                force ||
                lastMirrorBytes < 0 ||
                now - lastMirrorAttemptMs >= MIRROR_INTERVAL_MS ||
                total - lastMirrorBytes >= MIRROR_DELTA_BYTES
            ) {
                lastMirrorAttemptMs = now
                lastMirrorBytes = total
                return true
            }
            return false
        }
    }

    private fun syncSnapshot(
        id: String,
        total: Long,
        timeoutMs: Int,
        forceMirror: Boolean
    ): Boolean {
        val payload = JSONObject()
            .put("install_id", id)
            .put("total_bytes", total)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val primaryCode = postJson(SYNC_URLS[0], payload, timeoutMs, "POST")
        if (primaryCode in 200..299) {
            if (forceMirror) syncFirestore(id, total, timeoutMs)
            return true
        }
        if (!mirrorAllowed(id, total, forceMirror)) return false
        for (index in 1 until SYNC_URLS.size) {
            val code = postJson(SYNC_URLS[index], payload, timeoutMs, "POST")
            if (code in 200..299) return true
        }
        return syncFirestore(id, total, timeoutMs)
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
