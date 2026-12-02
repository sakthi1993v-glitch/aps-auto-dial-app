package com.apsconnect.autodial

import android.app.Notification
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.text.format.DateFormat
import android.webkit.CookieManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal object QuickCallNotes {
    private const val CHANNEL = "aps_quick_call_notes"
    private const val PREFS = "quick_call_notes"
    private const val ID = 8602
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private const val MAX_DRAFTS = 40
    const val REPLY = "quick-note-text"
    const val EVENT_ID = "quick-note-event"
    const val OWNER = "quick-note-owner"
    private val worker = Executors.newSingleThreadExecutor()
    private val reviewWorker = Executors.newSingleThreadExecutor()
    private val draining = AtomicBoolean(false)
    private val checkingReviews = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())

    fun owner(cookie: String = cookie()): String? =
        LiveCookiePolicy.authToken(cookie)?.let { token ->
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
                .joinToString("") { part -> "%02x".format(part.toInt() and 0xff) }
        }

    private fun cookie() = CookieManager.getInstance().getCookie(LiveCallReporter.BASE).orEmpty()
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun completed(context: Context, call: QuickCallNotePolicy.Call, ownerKey: String) {
        val app = context.applicationContext
        resolve(app, call, ownerKey, 1_500, 0)
    }

    private fun resolve(context: Context, call: QuickCallNotePolicy.Call, ownerKey: String, delay: Long, attempt: Int) {
        handler.postDelayed({
            worker.execute {
                if (owner() != ownerKey || !LiveCallReporter.enabled(context)) return@execute
                val row = runCatching { findCallLogRow(context, call) }.getOrNull()
                if (row == null) {
                    if (attempt < 2) resolve(context, call, ownerKey, 4_500, attempt + 1)
                    return@execute
                }
                val storage = prefs(context)
                if (storage.contains(row.eventId)) return@execute
                val draft = JSONObject().put("owner", ownerKey).put("at", System.currentTimeMillis())
                    .put("suffix", row.phone.takeLast(4)).put("direction", row.direction)
                if (!storage.edit().putString(row.eventId, draft.toString()).commit()) return@execute
                prune(context, ownerKey)
                val direction = if (row.direction == "incoming") "Incoming" else "Outgoing"
                notify(context, row.eventId, ownerKey, "Office call ended", "$direction · ••••${row.phone.takeLast(4)}", allowReply = true)
                CallLogReporter.syncCallLog(context)
            }
        }, delay)
    }

    private fun findCallLogRow(context: Context, call: QuickCallNotePolicy.Call): QuickCallNotePolicy.Row? {
        val office = OfficeSim.setupSnapshot(context)
        if (office.hold || office.chosen == null) return null
        val log = CallLog.Calls.CONTENT_URI
        val columns = arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.TYPE, CallLog.Calls.DURATION,
            CallLog.Calls.PHONE_ACCOUNT_ID, CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME, CallLog.Calls.NUMBER_PRESENTATION)
        val rows = mutableListOf<QuickCallNotePolicy.Row>()
        context.contentResolver.query(log, columns, "${CallLog.Calls.DATE} BETWEEN ? AND ?",
            arrayOf((call.createdAt - 5_000).toString(), (call.createdAt + 5_000).toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getInt(7) != CallLog.Calls.PRESENTATION_ALLOWED ||
                    OfficeSim.classify(cursor.getString(5), cursor.getString(6), office) != OfficeSim.Match.CHOSEN) continue
                val phone = QuickCallNotePolicy.phone(cursor.getString(1)) ?: continue
                val direction = when (cursor.getInt(3)) {
                    CallLog.Calls.INCOMING_TYPE -> "incoming"
                    CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                    else -> continue
                }
                val date = cursor.getLong(2)
                rows.add(QuickCallNotePolicy.Row("${cursor.getLong(0)}-$date", phone, date, direction, cursor.getInt(4)))
            }
        }
        return QuickCallNotePolicy.match(call, rows)
    }

    private fun notify(context: Context, eventId: String, ownerKey: String, title: String, text: String, allowReply: Boolean) {
        if (owner() != ownerKey || !NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Office call notes", NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            })
        }
        val builder = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.sym_call_outgoing)
            .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(NotificationCompat.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.sym_call_outgoing)
                .setContentTitle("APS Connect").build())
        val reviewIntent = Intent(context, QuickCallNoteReviewActivity::class.java)
            .setAction("com.apsconnect.autodial.REVIEW_QUICK_NOTE.$eventId")
            .putExtra(EVENT_ID, eventId).putExtra(OWNER, ownerKey)
        val review = PendingIntent.getActivity(context, ID, reviewIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        builder.setContentIntent(review)
        if (title != "Quick Note saved") builder.addAction(0, "Review", review)
        if (allowReply) {
            val intent = Intent(context, QuickCallNoteReceiver::class.java)
                .setAction("com.apsconnect.autodial.QUICK_NOTE.$eventId")
                .putExtra(EVENT_ID, eventId).putExtra(OWNER, ownerKey)
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val reply = PendingIntent.getBroadcast(context, ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
            val remote = RemoteInput.Builder(REPLY).setLabel("Call note").build()
            builder.addAction(NotificationCompat.Action.Builder(0, "Quick Note", reply).addRemoteInput(remote)
                .setAuthenticationRequired(true).build())
        }
        try {
            manager.notify(eventId, ID, builder.build())
        } catch (_: SecurityException) {
            // Notification permission can change between the check and delivery.
        }
    }

    fun reply(context: Context, intent: Intent, finished: () -> Unit) {
        val eventId = intent.getStringExtra(EVENT_ID)
        val ownerKey = intent.getStringExtra(OWNER)
        val note = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY)?.toString()?.trim()
        worker.execute {
            try {
                if (eventId == null || ownerKey == null || owner() != ownerKey) return@execute
                val storage = prefs(context)
                val draft = authorizedDraft(context, eventId, ownerKey) ?: return@execute
                if (draft.optBoolean("finished")) return@execute
                if (note.isNullOrBlank() || note.length > 600) {
                    notify(context, eventId, ownerKey, "Quick Note", "Enter between 1 and 600 characters", allowReply = true)
                    return@execute
                }
                if (draft.has("note")) return@execute
                if (!storage.edit().putString(eventId, draft.put("note", note).toString()).commit()) {
                    notify(context, eventId, ownerKey, "Quick Note", "Couldn't save on this device. Try again.", allowReply = true)
                    return@execute
                }
                notify(context, eventId, ownerKey, "Quick Note saved on this phone", "Waiting to sync with CRM", allowReply = false)
                worker.execute { send(context, eventId, ownerKey, draft) }
            } finally {
                finished()
            }
        }
    }

    fun retryPending(context: Context) {
        val app = context.applicationContext
        reconcileReviews(app)
        if (!draining.compareAndSet(false, true)) return
        worker.execute {
            try {
                val ownerKey = owner() ?: return@execute
                prune(app, ownerKey)
                for (id in prefs(app).all.keys.take(MAX_DRAFTS)) {
                    val draft = stored(app, id) ?: continue
                    if (!draft.optBoolean("finished") && !draft.optBoolean("review") && draft.has("note")) {
                        send(app, id, ownerKey, draft)
                        // Yield between requests so a new notification reply can be persisted.
                        break
                    }
                }
            } finally {
                draining.set(false)
            }
        }
    }

    fun authorizedDraft(context: Context, eventId: String?, ownerKey: String?): JSONObject? {
        if (eventId == null || !eventId.matches(Regex("[0-9]+-[0-9]+")) || ownerKey == null || owner() != ownerKey) return null
        val draft = stored(context, eventId) ?: return null
        if (draft.optString("owner") != ownerKey || System.currentTimeMillis() - draft.optLong("at") > MAX_AGE_MS) return null
        return draft
    }

    fun pending(context: Context, ownerKey: String?): List<Pair<String, JSONObject>> =
        prefs(context).all.keys.mapNotNull { id ->
            authorizedDraft(context, id, ownerKey)?.takeUnless { it.optBoolean("finished") }?.let { id to it }
        }.sortedByDescending { it.second.optLong("at") }

    fun openForReview(context: Context, eventId: String, ownerKey: String?) {
        markForReview(context.applicationContext, eventId, ownerKey)
    }

    fun reconcileReviews(context: Context, onCleared: (() -> Unit)? = null) {
        val app = context.applicationContext
        if (!checkingReviews.compareAndSet(false, true)) return
        reviewWorker.execute {
            var updated = false
            try {
                val auth = cookie()
                val ownerKey = owner(auth) ?: return@execute
                val reviewed = pending(app, ownerKey).filter { (_, draft) -> draft.optBoolean("review") }
                for ((eventId, _) in reviewed) {
                    if (owner() != ownerKey) break
                    val (status, response) = request(auth, "GET", "?eventId=${android.net.Uri.encode(eventId)}") ?: break
                    if (status == 404) continue // the call-log upload for this draft can still be pending
                    if (status !in 200..299 || response == null) break
                    if (response.opt("saved") != true) continue
                    updated = recordSaved(app, eventId, ownerKey) || updated
                }
            } finally {
                checkingReviews.set(false)
                if (updated && onCleared != null) handler.post { onCleared() }
            }
        }
    }

    private fun stored(context: Context, eventId: String): JSONObject? =
        prefs(context).getString(eventId, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun prune(context: Context, ownerKey: String) {
        val storage = prefs(context)
        val oldest = System.currentTimeMillis() - MAX_AGE_MS
        val candidates = storage.all.keys.map { it to stored(context, it) }.sortedByDescending { it.second?.optLong("at") ?: 0 }
        val edit = storage.edit()
        for ((index, pair) in candidates.withIndex()) {
            val (id, draft) = pair
            if (index >= MAX_DRAFTS || draft == null || draft.optLong("at") < oldest || draft.optString("owner") != ownerKey) {
                edit.remove(id)
                context.getSystemService(NotificationManager::class.java).cancel(id, ID)
            }
        }
        edit.apply()
    }

    private fun send(context: Context, eventId: String, ownerKey: String, draft: JSONObject) {
        val auth = cookie()
        if (owner(auth) != ownerKey || draft.optString("owner") != ownerKey || !LiveCallReporter.enabled(context)) return
        val payload = JSONObject().put("eventId", eventId).put("note", draft.getString("note"))
        val result = request(auth, "POST", "", payload) ?: return
        if (result.first in 200..299 && result.second?.optBoolean("ok") == true) {
            recordSaved(context, eventId, ownerKey)
        } else if (result.first == 409) {
            if (markForReview(context, eventId, ownerKey)) {
                notify(context, eventId, ownerKey, "Quick Note needs review", "The note remains on this phone", allowReply = false)
            }
        }
    }

    @Synchronized
    private fun markForReview(context: Context, eventId: String, ownerKey: String?): Boolean {
        val draft = authorizedDraft(context, eventId, ownerKey) ?: return false
        if (draft.optBoolean("finished")) return false
        prefs(context).edit().putString(eventId, draft.put("review", true).toString()).apply()
        return true
    }

    @Synchronized
    private fun recordSaved(context: Context, eventId: String, ownerKey: String): Boolean {
        val draft = authorizedDraft(context, eventId, ownerKey) ?: return false
        if (draft.optBoolean("finished")) return false
        val receipt = JSONObject().put("owner", ownerKey).put("at", draft.optLong("at")).put("finished", true)
        prefs(context).edit().putString(eventId, receipt.toString()).apply()
        notify(context, eventId, ownerKey, "Quick Note saved", "Added to CRM Lead History", allowReply = false)
        return true
    }

    private fun request(auth: String, method: String, query: String, payload: JSONObject? = null): Pair<Int, JSONObject?>? =
        runCatching {
            val connection = URL(LiveCallReporter.BASE + "/crm/api/quick-call-note" + query).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 3_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("Cookie", auth)
                if (payload != null) {
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.doOutput = true
                    connection.outputStream.use { it.write(payload.toString().toByteArray()) }
                }
                val status = connection.responseCode
                val body = if (status in 200..299) connection.inputStream else connection.errorStream
                status to (body?.bufferedReader()?.use { runCatching { JSONObject(it.readText()) }.getOrNull() })
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
}

class QuickCallNoteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        QuickCallNotes.reply(context.applicationContext, intent) { result.finish() }
    }
}

class QuickCallNoteReviewActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val eventId = intent.getStringExtra(QuickCallNotes.EVENT_ID)
        val ownerKey = intent.getStringExtra(QuickCallNotes.OWNER)
        if (eventId == null) {
            showPending()
        } else {
            showDraft(eventId, ownerKey)
        }
    }

    private fun showPending(reconcile: Boolean = true) {
        val ownerKey = QuickCallNotes.owner()
        val rows = QuickCallNotes.pending(this, ownerKey)
        val dateTime = DateFormat.getMediumDateFormat(this)
        val time = DateFormat.getTimeFormat(this)
        val labels = rows.map { (_, draft) ->
            val date = Date(draft.optLong("at"))
            val status = if (draft.has("note")) "Draft" else "Add Note"
            val direction = if (draft.optString("direction") == "incoming") "Incoming" else "Outgoing"
            "${dateTime.format(date)} ${time.format(date)} · $direction ••••${draft.optString("suffix")} · $status"
        }
        val dialog = AlertDialog.Builder(this).setTitle("Office call notes").setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() }
        if (rows.isEmpty()) {
            dialog.setMessage("No pending call notes.")
        } else {
            dialog.setItems(labels.toTypedArray()) { _, index -> showDraft(rows[index].first, ownerKey) }
        }
        val shown = dialog.show()
        if (reconcile) {
            QuickCallNotes.reconcileReviews(this) {
                if (shown.isShowing && !isFinishing && !isDestroyed) {
                    shown.dismiss()
                    showPending(reconcile = false)
                }
            }
        }
    }

    private fun showDraft(eventId: String, ownerKey: String?) {
        val draft = QuickCallNotes.authorizedDraft(this, eventId, ownerKey)
        if (draft == null) {
            finish()
            return
        }
        if (draft.optBoolean("finished")) {
            finish()
            return
        }
        val note = draft.optString("note")
        val openCrm = {
            QuickCallNotes.openForReview(this, eventId, ownerKey)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(QuickCallNotes.EVENT_ID, eventId).putExtra(QuickCallNotes.OWNER, ownerKey))
            finish()
        }
        if (note.isBlank()) {
            openCrm()
            return
        }
        AlertDialog.Builder(this).setTitle("Quick Note draft").setMessage(note)
            .setPositiveButton("Copy and open CRM") { _, _ ->
                if (QuickCallNotes.authorizedDraft(this, eventId, ownerKey) != null) {
                    val clip = ClipData.newPlainText("Quick Note", note)
                    if (Build.VERSION.SDK_INT >= 24) {
                        clip.description.extras = android.os.PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                    }
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    openCrm()
                } else finish()
            }.setNegativeButton("Close") { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }
}
