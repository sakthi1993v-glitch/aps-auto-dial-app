package com.apsconnect.autodial

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/** Opt-in sync of files made by the phone's own recorder. This does not turn Android call recording on. */
object RecordingSync {
    private const val PREFS = "office_recording_sync"
    private const val ENABLED_SINCE = "enabled_since_ms"
    private const val URL_UPLOAD = "https://agent.adiparasakthicharitabletrust.in/crm/api/recordings"
    private const val MAX_BYTES = 12L * 1024 * 1024
    private const val MAX_AGE_MS = 3L * 24 * 60 * 60 * 1000
    private val running = AtomicBoolean(false)
    private val lock = Any()
    private val syncLock = Any()
    private fun atMillis(value: String): Long = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(value)?.time ?: 0L
    } catch (_: Exception) { 0L }
    private fun usedFiles(context: Context): Set<String> = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString("used_files", "")!!.split('\n').filter { it.isNotEmpty() }.toSet()
    private fun markUsed(context: Context, uri: Uri) {
        val keep = (usedFiles(context).toList().takeLast(499) + uri.toString()).distinct().takeLast(500)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("used_files", keep.joinToString("\n")).apply()
    }

    fun enabled(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)
    fun folder(context: Context): Uri? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString("folder", null)?.let(Uri::parse)
    fun folderReady(context: Context): Boolean {
        val uri = folder(context) ?: return false
        return context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    }
    fun pendingCount(context: Context): Int = synchronized(lock) { queue(context).length() }
    /** Read-only setup check. A visible audio file is not proof that call matching will succeed. */
    fun visibleAudioCount(context: Context): Int {
        if (!folderReady(context)) throw IllegalStateException("Recorder folder is not readable")
        return files(context, folder(context) ?: throw IllegalStateException("Recorder folder is missing")).size
    }
    /** Legacy ON users had no consent timestamp. Start a new window and drop old unsent audio. */
    fun ensureConsentEpoch(context: Context) = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("enabled", false) && prefs.getLong(ENABLED_SINCE, 0L) <= 0L) {
            prefs.edit().putLong(ENABLED_SINCE, System.currentTimeMillis())
                .putString("pending", "[]").commit()
        }
    }
    fun setEnabled(context: Context, value: Boolean) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val wasEnabled = prefs.getBoolean("enabled", false)
            val edit = prefs.edit().putBoolean("enabled", value)
            if (value && (!wasEnabled || prefs.getLong(ENABLED_SINCE, 0L) <= 0L)) {
                edit.putLong(ENABLED_SINCE, System.currentTimeMillis()).putString("pending", "[]")
            }
            if (!value) edit.putLong(ENABLED_SINCE, 0L).putString("pending", "[]")
            edit.commit() // consent cutoff must be durable before scheduling/uploading
        }
        RecordingCatchupJob.schedule(context)
        if (value) syncPending(context)
    }
    fun setFolder(context: Context, uri: Uri) {
        context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("folder", uri.toString()).apply()
        RecordingCatchupJob.schedule(context)
        syncPending(context)
    }
    private fun queue(context: Context): JSONArray = try {
        JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("pending", "[]"))
    } catch (_: Exception) { JSONArray() }
    private fun writeQueue(context: Context, arr: JSONArray) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("pending", arr.toString()).apply()
    }
    fun noteAccepted(context: Context, ev: JSONObject) {
        if (!enabled(context) || !folderReady(context) || !ev.optBoolean("answered")) return
        val office = OfficeSim.snapshot(context)
        if (office.hold || office.chosen == null) return // audio needs an identified Office SIM, even on one-SIM phones
        if (ev.optString("type") !in listOf("incoming", "outgoing")) return
        val eventId = ev.optString("eventId")
        if (!Regex("[A-Za-z0-9_-]{3,80}").matches(eventId)) return
        synchronized(lock) {
            ensureConsentEpoch(context)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!RecordingConsentPolicy.canQueue(prefs.getBoolean("enabled", false),
                    prefs.getLong(ENABLED_SINCE, 0L), atMillis(ev.optString("at")))) return
            val q = queue(context)
            if ((0 until q.length()).any { q.optJSONObject(it)?.optString("eventId") == eventId }) return
            val keep = JSONArray()
            for (i in maxOf(0, q.length() - 199) until q.length()) keep.put(q.get(i))
            keep.put(JSONObject().put("eventId", eventId).put("phone", ev.optString("phone"))
                .put("at", ev.optString("at")).put("durationSec", ev.optInt("durationSec")))
            writeQueue(context, keep)
        }
        syncPending(context)
    }
    private data class AudioFile(val uri: Uri, val name: String, val modified: Long, val size: Long, val type: String)
    private fun files(context: Context, tree: Uri): List<AudioFile> {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE)
        val out = ArrayList<AudioFile>()
        (resolver.query(children, cols, null, null, null)
            ?: throw IllegalStateException("Recorder folder query failed")).use { cursor ->
            while (cursor.moveToNext() && out.size < 1000) {
                val name = cursor.getString(1) ?: continue
                val type = when (name.substringAfterLast('.', "").lowercase()) {
                    "mp3" -> "audio/mpeg"; "m4a", "mp4" -> "audio/mp4"; "3gp" -> "audio/3gpp"
                    "amr" -> "audio/amr"; "wav" -> "audio/wav"; "ogg" -> "audio/ogg"; else -> continue
                }
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                if (size < 1024 || size > MAX_BYTES) continue
                val modified = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0))
                out.add(AudioFile(uri, name, modified, size, type))
            }
        }
        return out
    }
    private fun match(ev: JSONObject, files: List<AudioFile>): AudioFile? {
        val digits = ev.optString("phone").filter(Char::isDigit).takeLast(10)
        val start = atMillis(ev.optString("at"))
        if (digits.length != 10 || start <= 0) return null
        val end = start + ev.optLong("durationSec").coerceIn(0, 14400) * 1000
        // Filename must contain the call number, and file's modified time must fit the call.
        // A timestamp-only filename or two candidate files is ambiguous: never guess.
        val matches = files.filter { it.name.filter(Char::isDigit).contains(digits) &&
            it.modified >= start - 120000 && it.modified <= end + 600000 }
        return matches.singleOrNull()
    }
    private fun send(context: Context, ev: JSONObject, file: AudioFile): Boolean {
        val conn = URL(URL_UPLOAD).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"; conn.doOutput = true
            conn.setRequestProperty("Content-Type", file.type)
            conn.setRequestProperty("X-Recording-Event-Id", ev.optString("eventId"))
            CookieManager.getInstance().getCookie("https://agent.adiparasakthicharitabletrust.in")
                ?.let { conn.setRequestProperty("Cookie", it) }
            conn.setFixedLengthStreamingMode(file.size.toInt())
            conn.connectTimeout = 8000; conn.readTimeout = 30000
            context.contentResolver.openInputStream(file.uri)?.use { source ->
                conn.outputStream.use { target -> source.copyTo(target) }
            } ?: return false
            val code = conn.responseCode
            if (code in 200..299) conn.inputStream.close() else conn.errorStream?.close()
            code in 200..299
        } finally { conn.disconnect() }
    }
    fun syncPending(context: Context) {
        if (!enabled(context) || !folderReady(context) || !running.compareAndSet(false, true)) return
        Thread {
            try {
                synchronized(syncLock) { syncPendingNow(context) }
            } finally { running.set(false) }
        }.start()
    }

    /** JobService waits for this work before reporting completion to Android. */
    fun syncPendingBlocking(context: Context) = synchronized(syncLock) { syncPendingNow(context) }

    private fun syncPendingNow(context: Context) {
        ensureConsentEpoch(context)
        if (!enabled(context) || !folderReady(context)) return
        try {
                val tree = folder(context) ?: return
                val alreadyUsed = usedFiles(context)
                val files = files(context, tree).filter { it.uri.toString() !in alreadyUsed }
                val q = synchronized(lock) { queue(context) }
                val done = HashSet<String>()
                val used = HashSet<Uri>()
                val cutoff = System.currentTimeMillis() - MAX_AGE_MS
                for (i in 0 until q.length()) {
                    if (!enabled(context)) break
                    val ev = q.optJSONObject(i) ?: continue
                    val id = ev.optString("eventId")
                    val at = atMillis(ev.optString("at"))
                    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    if (!RecordingConsentPolicy.canQueue(prefs.getBoolean("enabled", false),
                            prefs.getLong(ENABLED_SINCE, 0L), at)) { done.add(id); continue }
                    if (at < cutoff) { done.add(id); continue }
                    val file = match(ev, files) ?: continue
                    if (!used.add(file.uri)) continue
                    try { if (send(context, ev, file)) { done.add(id); markUsed(context, file.uri) } }
                    catch (error: Exception) { Log.w("RecordingSync", "Upload pending: ${error.javaClass.simpleName}") }
                }
                if (done.isNotEmpty()) synchronized(lock) {
                    val current = queue(context); val remaining = JSONArray()
                    for (i in 0 until current.length()) {
                        val ev = current.optJSONObject(i) ?: continue
                        if (ev.optString("eventId") !in done) remaining.put(ev)
                    }
                    writeQueue(context, remaining)
                }
        } catch (error: Exception) {
            Log.w("RecordingSync", "Recorder folder unavailable: ${error.javaClass.simpleName}")
        }
    }
}
