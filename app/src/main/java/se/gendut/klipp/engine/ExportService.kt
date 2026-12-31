package se.gendut.klipp.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.MediaStore
import kotlinx.coroutines.cancel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import se.gendut.klipp.R
import se.gendut.klipp.Str

/**
 * The export's owner while it runs: in the foreground (a notification with its progress) it runs the job [ExportJobs]
 * hands it, in its own scope, and stops when the job has ended. The screen that asked for the export may go away (HOME,
 * Back, the lock, swiped from Recents) – the job goes on as long as the process and this service live.
 *
 * Not allowed into the foreground: the job is not run (the screen says so, nothing is made). Android's time limit
 * ([onTimeout]) or the service stopped from outside ([onDestroy]): the job is cancelled, not left to run unprotected.
 * If the process dies anyway, [ExportGuard] notices it at the next start: the export is reported as saved only if its
 * file was published whole, otherwise as interrupted with its half-written entry and temporary files removed.
 */
class ExportService : Service() {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate)
    private var running = false
    /** The latest start delivered here: the service stops for it only, never for one on its way (see [done]). */
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val id = intent?.getLongExtra(EXTRA_ID, -1L) ?: -1L
        // (one job per service: a second start while one runs is not a new job)
        if (running) return START_NOT_STICKY
        val n = notification(this, intent?.getStringExtra(EXTRA_NAME).orEmpty(), -1)
        // (the type must be named on Android 14+; media processing exists from Android 15, data sync before it)
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        try {
            startForeground(ID, n, type)
        } catch (e: Exception) {
            // not allowed into the foreground now (Android 12+ from the background, the time limit used up …): the job
            // is not started – an export without the protection would be lost the moment the app is left
            se.gendut.klipp.CrashReport.note("export service: ${e.javaClass.simpleName} ${e.message}")
            ExportJobs.denied(id, e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        current = this
        // (set before the run: a job that ends at once has called done() by the time run returns)
        running = true
        if (!ExportJobs.run(applicationContext, id, scope) { done() }) done()
        return START_NOT_STICKY
    }

    /**
     * Stopped for the latest start delivered: with a newer one on its way (an export cancelled before it began, or just
     * ended, and the next asked for) the service stays for it. An unconditional stop took the next export with it.
     */
    private fun done() {
        running = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(lastStart)
    }

    /**
     * Android 15+: the media processing type's time is up (six hours in a day). The job is stopped, and the service at
     * once (Android ends the app if it doesn't stop within seconds); the job's end follows as cancelled.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        // A timeout may arrive after done(). This service has no work left, and the
        // global job may already belong to a newer start waiting for its own service.
        if (!running) {
            stopSelf(startId)
            return
        }
        se.gendut.klipp.CrashReport.note("export service: time limit reached (type $fgsType) – the export is stopped")
        ExportJobs.cancel(ExportJobs.Reason.TIMEOUT)
        done()
    }

    override fun onDestroy() {
        if (current === this) current = null
        // stopped from outside while the job runs: the job goes with it (after the job's own end there is none of this
        // service's – one waiting then is the next export's, for a new service)
        if (running) ExportJobs.cancel(ExportJobs.Reason.SERVICE_STOPPED)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ID = 4711
        private const val CHANNEL = "export"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_ID = "id"

        private fun notification(c: Context, name: String, percent: Int): Notification {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, Str.t(R.string.exportservice_channel), NotificationManager.IMPORTANCE_LOW))
            }
            val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                PendingIntent.getActivity(c, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            return NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify_export)
                .setContentTitle(Str.t(R.string.exportservice_title))
                .setContentText(name)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setProgress(100, percent.coerceAtLeast(0), percent < 0)
                .setContentIntent(open)
                .build()
        }

        /** The running service (the test build's time limit test point calls its [onTimeout]). */
        @Volatile var current: ExportService? = null
            private set

        /** Asks for the service for job [id]; throws if Android refuses (ForegroundServiceStartNotAllowedException). */
        fun start(c: Context, id: Long, name: String) {
            if (ExportTestPoints.takeRefusal()) {
                val msg = "test point: the foreground start refused"
                throw if (Build.VERSION.SDK_INT >= 31) android.app.ForegroundServiceStartNotAllowedException(msg) else IllegalStateException(msg)
            }
            c.startForegroundService(Intent(c, ExportService::class.java).putExtra(EXTRA_ID, id).putExtra(EXTRA_NAME, name))
        }

        /** The notification's progress (only while a job runs – [ExportJobs] decides). */
        fun progress(c: Context, name: String, percent: Int) {
            runCatching { c.getSystemService(NotificationManager::class.java).notify(ID, notification(c, name, percent)) }
        }
    }
}

/**
 * Remembers that a video export is running (in preferences, written before it starts), so that an export lost with the
 * process is reported at the next start instead of passing unnoticed – and what became of its file in Movies, so that
 * what the app says always agrees with what is there: "saved" only for a whole, published file, "no file was saved"
 * only when none is left (a half-written entry is removed).
 */
object ExportGuard {
    /**
     * What the editor says about an export that ended while no screen watched: its name, and whether its file was saved
     * ([failure]: it failed, with this error, rather than being stopped); [place]: where a saved file went, as the
     * folder is named (ExportPlace.labelOf) – null: not known. [fileUri] and [fileMime]: the saved file, to open or share.
     */
    data class Notice(val name: String, val saved: Boolean, val failure: String? = null, val place: String? = null, val detail: String? = null,
                      val fileUri: Uri? = null, val fileMime: String? = null)

    /** What a film is shared as (an export without a sound format of its own). */
    const val FILM_MIME = "video/mp4"

    /** Set when the last export ended unseen (cut off with the process, ended with no screen); shown once by the editor. */
    var notice by androidx.compose.runtime.mutableStateOf<Notice?>(null)

    /**
     * An export that ended with no screen watching: [notice], and in the preferences too, so that the next start says
     * it if the process goes before a screen has ([interrupted] reads it back once). It was in memory only: a failure
     * at the end of an export left unattended was lost with the process (A15-F34).
     */
    fun keep(c: Context, n: Notice) {
        notice = n
        prefs(c).edit().putString("notice", n.name).putString("noticeUri", n.fileUri?.toString()).putString("noticeMime", n.fileMime).putString("noticeDetail", n.detail).putBoolean("noticeSaved", n.saved).putString("noticeInstall", installId(c))
            .apply { if (n.failure != null) putString("noticeFailure", n.failure) else remove("noticeFailure") }
            .apply { if (n.place != null) putString("noticePlace", n.place) else remove("noticePlace") }.commit()
    }

    /** The notice has been read: gone, from the preferences too. */
    fun dismiss(c: Context) {
        notice = null
        prefs(c).edit().remove("notice").remove("noticeUri").remove("noticeMime").remove("noticeDetail").remove("noticeSaved").remove("noticeFailure").remove("noticePlace").remove("noticeInstall").commit()
    }

    /** The export's entries in Movies (MediaStore; tests put in their own). */
    interface Entries {
        /** The entry: true pending (being written), false published, null gone. */
        fun pending(c: Context, uri: Uri): Boolean?
        /** This app's own pending entries in Movies/Klipp made before [before] (seconds since 1970). */
        fun ownPending(c: Context, before: Long): List<Uri>
        fun delete(c: Context, uri: Uri)
        /**
         * A document in a chosen folder ([ExportPublish.Folder]), whose export was to be [length] bytes (0: not noted):
         * true whole – the size, and it opens as a video –, false known to be cut off, null can't be told now (the folder
         * or its provider can't be reached, it doesn't say the size). Only a false one is ever removed.
         */
        fun whole(c: Context, uri: Uri, length: Long): Boolean? = false
    }

    internal var entries: Entries = MediaStoreEntries

    private fun prefs(c: Context) = c.getSharedPreferences("export_guard", Context.MODE_PRIVATE)

    /**
     * This installation's own id, kept where no backup or transfer reaches ([Context.getNoBackupFilesDir]): an export's
     * marks carry it, and marks of another installation (a backup an older Klipp let the system restore, a copy tool)
     * are never taken for this one's job – nor is an entry they name deleted (the alpha.15 review's F10).
     */
    internal fun installId(c: Context): String = synchronized(this) {
        val f = java.io.File(c.noBackupFilesDir, "install_id")
        f.takeIf { it.length() > 0 }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
            ?: java.util.UUID.randomUUID().toString().also { id -> runCatching { f.parentFile?.mkdirs(); f.writeText(id) } }
    }

    /**
     * Whether marks stamped [install] (null: made before marks were stamped) and begun at [since] (ms) are this
     * installation's: its own id, or unstamped and not older than the app's install.
     */
    private fun ours(c: Context, install: String?, since: Long?): Boolean {
        if (install != null) return install == installId(c)
        val installed = runCatching { c.packageManager.getPackageInfo(c.packageName, 0).firstInstallTime }.getOrDefault(0L)
        return since == null || since >= installed
    }

    private var checked = false

    /** Once per process: [interrupted] into [notice], and this app's half-written entries in Movies removed. */
    fun checkOnce(c: Context) {
        if (checked) return
        checked = true
        val recover = captureInterrupted(c)
        Thread({
            val previous = recover()
            if (previous != null) android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (notice == null) notice = previous
            }
        }, "export-recovery").start()
        val since = processStart()
        Thread({ runCatching { sweep(c, since) } }, "export-sweep").start()
    }

    /** When this process started, in seconds since 1970 (as MediaStore dates its entries). */
    private fun processStart(): Long {
        val ago = android.os.SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime()
        return (System.currentTimeMillis() - ago.coerceAtLeast(0)) / 1000
    }

    /** The export marked as running (as in the preferences; diagnostics). */
    @Volatile var marked: String? = null
        private set

    /** The job has begun (in the foreground): marked before any work. */
    fun begin(c: Context, name: String, soundMime: String? = null) {
        marked = name
        if (!prefs(c).edit().putString("running", name).putString("runningMime", soundMime).putLong("since", System.currentTimeMillis()).putString("install", installId(c)).remove("file").remove("length").remove("published").commit())
            throw java.io.IOException("Could not save export recovery information")
    }

    /** The export's entry in Movies was made (pending, nothing written yet): recorded first, so a death leaves no trace. */
    fun writing(c: Context, uri: Uri, length: Long = 0): Unit = synchronized(this) {
        // (a provider may give a new document an old one's address: no longer a half file to remove)
        written += uri.toString()
        val left = leftOf(c).let { l -> org.json.JSONArray().apply { for (i in 0 until l.length()) l.getJSONObject(i).let { if (it.getString("uri") != uri.toString()) put(it) } } }
        if (!prefs(c).edit().putString("file", uri.toString()).putLong("length", length).putString(LEFT, left.toString()).commit())
            throw java.io.IOException("Could not save export recovery information")
    }

    /** Half-written documents a folder's provider didn't remove: tried again at the next starts ([removeLeft]). */
    private const val LEFT = "left"
    private const val LEFT_TRIES = 8
    /** Addresses this process's exports have written to: never removed as an earlier one's half file. */
    private val written: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun leftOf(c: Context): org.json.JSONArray {
        val raw = runCatching { org.json.JSONArray(prefs(c).getString(LEFT, "[]")) }.getOrDefault(org.json.JSONArray())
        return org.json.JSONArray().apply {
            for (i in 0 until raw.length()) {
                val o = raw.opt(i) as? org.json.JSONObject ?: continue
                val uri = o.opt("uri") as? String ?: continue
                if (uri.isNotEmpty()) put(o)
            }
        }
    }

    private fun leftEntry(c: Context, uri: Uri, length: Long) =
        org.json.JSONObject().put("uri", uri.toString()).put("length", length).put("install", installId(c))

    /** The half file at [uri] (its export was to be [length] bytes) couldn't be removed: kept in mind. */
    fun leave(c: Context, uri: Uri, length: Long): Unit = synchronized(this) {
        if (uri.authority == MediaStore.AUTHORITY) return // (its pending entries: [sweep])
        prefs(c).edit().putString(LEFT, leftOf(c).put(leftEntry(c, uri, length)).toString()).commit()
    }

    /**
     * The half files still in mind removed, or forgotten: whole after all, gone, or not reachable at [LEFT_TRIES] starts.
     * [but]: the one the ended export was writing, decided by its own check. Returns whether that one is whole.
     */
    private fun removeLeft(c: Context, but: Uri?): Boolean {
        val list = synchronized(this) { leftOf(c) }
        val done = HashSet<String>()
        var saved = false
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val u = Uri.parse(o.getString("uri"))
            // (another installation's: not this one's to touch)
            if (o.optString("install") != installId(c)) { done += u.toString(); continue }
            when (runCatching { entries.whole(c, u, o.optLong("length")) }.getOrNull()) {
                true -> { done += u.toString(); if (u == but) saved = true }
                false -> if (u.toString() in written) done += u.toString() // (an export since has that address)
                else runCatching { entries.delete(c, u) }.onSuccess { done += u.toString() }
                    .onFailure { se.gendut.klipp.CrashReport.note("export: half file not removed: ${it.message}") }
                null -> Unit
            }
        }
        // (read again: an export begun meanwhile may have added its own)
        synchronized(this) {
            val now = leftOf(c)
            val seen = (0 until list.length()).mapTo(HashSet()) { list.getJSONObject(it).getString("uri") }
            val keep = org.json.JSONArray()
            for (i in 0 until now.length()) {
                val o = now.getJSONObject(i)
                val u = o.getString("uri")
                if (u in done) continue
                if (u in seen) { val n = o.optInt("tries") + 1; if (n >= LEFT_TRIES) continue; o.put("tries", n) }
                keep.put(o)
            }
            if (now.length() > 0) prefs(c).edit().apply { if (keep.length() == 0) remove(LEFT) else putString(LEFT, keep.toString()) }.commit()
        }
        return saved
    }

    /** The entry was published: the file is whole and in Movies. */
    fun published(c: Context) {
        // (not kept: the next start looks at the file itself, see [Entries.whole])
        if (!prefs(c).edit().putBoolean("published", true).commit()) se.gendut.klipp.CrashReport.note("export: published mark not written")
    }

    /** Whether this export's file has been published (whole, in Movies). */
    fun isPublished(c: Context) = prefs(c).getBoolean("published", false)

    /** The export's file (its entry in Movies or its document in the chosen folder), once it is being written. */
    fun file(c: Context): Uri? = prefs(c).getString("file", null)?.let(Uri::parse)

    /** The job has ended (its end decided): the marks go. */
    fun end(c: Context) {
        marked = null
        prefs(c).edit().remove("running").remove("runningMime").remove("since").remove("install").remove("file").remove("length").remove("published").commit()
    }

    /**
     * At start (a new process: nothing can be running): the export that ended with the old process, or null. Saved if
     * its file was published (also when the process died right after publishing, before it was noted); otherwise
     * interrupted, and its pending entry removed. Else the notice of one that ended unseen and was never shown ([keep]),
     * once. Clears the marks and removes the temporary files an export or a package leaves in the cache.
     */
    fun interrupted(c: Context): Notice? = captureInterrupted(c)()

    /** Detach only the previous process's marks and cache files before allowing
     * another job. The returned work may block in an external provider. */
    internal fun captureInterrupted(c: Context): () -> Notice? {
        written.clear() // (a new process: nothing written yet)
        val p = prefs(c)
        val kept = p.getString("notice", null)?.takeIf { ours(c, p.getString("noticeInstall", null), null) }
            ?.let { Notice(it, p.getBoolean("noticeSaved", false), p.getString("noticeFailure", null), p.getString("noticePlace", null), p.getString("noticeDetail", null),
                p.getString("noticeUri", null)?.let(Uri::parse), p.getString("noticeMime", null)) }
        p.edit().remove("notice").remove("noticeUri").remove("noticeMime").remove("noticeDetail").remove("noticeSaved").remove("noticeFailure").remove("noticePlace").remove("noticeInstall").apply()
        // (another installation's marks: dropped, nothing they name touched)
        val name = p.getString("running", null)?.takeIf { ours(c, p.getString("install", null), if (p.contains("since")) p.getLong("since", 0L) else null) }
        val mime = p.getString("runningMime", null)
        val file = p.getString("file", null)?.let { Uri.parse(it) }
        var saved = p.getBoolean("published", false)
        // a document in a chosen folder, not noted as published: whole or half is seen when its provider answers. It is
        // moved to the ones kept in mind in the same write that clears the marks – the process may go again before that
        val document = file?.takeIf { name != null && !saved && it.authority != MediaStore.AUTHORITY }
        p.edit().apply { if (document != null) putString(LEFT, leftOf(c).put(leftEntry(c, document, p.getLong("length", 0L))).toString()) }
            .remove("running").remove("runningMime").remove("since").remove("install").remove("file").remove("length").remove("published").commit()
        c.cacheDir.listFiles { f -> (f.name.startsWith("export_") && (f.extension == "mp4" || SoundFormat.entries.any { it.ext == f.extension })) || (f.name.startsWith("package_") && f.name.endsWith(".klipp")) }
            ?.forEach { runCatching { it.delete() } }
        return {
            if (removeLeft(c, document)) saved = true
            if (name != null && !saved && file != null && document == null && file.toString() !in written) {
                val pending = runCatching { entries.pending(c, file) }.getOrNull()
                // The provider may have blocked while a new export claimed this address.
                if (file.toString() !in written) when (pending) {
                    false -> saved = true
                    true -> runCatching { entries.delete(c, file) }.onFailure { se.gendut.klipp.CrashReport.note("export: pending entry not removed: ${it.message}") }
                    null -> Unit
                }
            }
            // (where a saved file went, from its own address: the place chosen may have changed since)
            name?.let { Notice(it, saved, fileUri = file.takeIf { saved }, fileMime = (mime ?: FILM_MIME).takeIf { saved && file != null }, place = if (saved) ExportPlace.labelOf(c, file) else null) } ?: kept
        }
    }

    /**
     * This app's pending entries in Movies/Klipp made before this process started ([before], seconds since 1970),
     * removed: they are half files left by exports cut off (Android would otherwise keep them hidden for a week). Only
     * those: the sweep runs beside the app, and an export started while it looked – after its check that none runs –
     * had its new entry listed and deleted with the leftovers. Skipped if an export has begun meanwhile.
     */
    fun sweep(c: Context, before: Long): Int {
        if (prefs(c).getString("running", null) != null) return 0
        // A provider can reuse an address. Never hold a lock across its calls. The delete also
        // checks IS_PENDING, though that cannot distinguish a newly inserted, unmarked pending row.
        val removed = entries.ownPending(c, before).count { uri ->
            uri.toString() !in written && runCatching { entries.delete(c, uri) }.isSuccess
        }
        if (removed > 0) se.gendut.klipp.CrashReport.note("export: $removed half-written file(s) removed from MediaStore")
        return removed
    }
}

/** The export's entries through MediaStore (pending ones included: only their owner, this app, sees them). */
internal object MediaStoreEntries : ExportGuard.Entries {
    private const val DIR = "Movies/Klipp/"

    private fun query(c: Context, uri: Uri, where: String?, args: Array<String>?): android.database.Cursor? {
        val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING)
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = android.os.Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                if (where != null) {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                    putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                }
            }
            c.contentResolver.query(uri, proj, b, null)
        } else {
            @Suppress("DEPRECATION")
            c.contentResolver.query(MediaStore.setIncludePending(uri), proj, where, args, null)
        }
    }

    // (a file in a folder the user chose is a document, not a MediaStore entry: it has no pending mark, see [whole])
    override fun pending(c: Context, uri: Uri): Boolean? =
        if (uri.authority != MediaStore.AUTHORITY) true
        else query(c, uri, null, null)?.use { if (it.moveToFirst()) it.getInt(1) == 1 else null }

    override fun whole(c: Context, uri: Uri, length: Long): Boolean? {
        val got = runCatching { c.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: return null
        // (longer than the export isn't what it wrote; as long, but not opening just now, isn't known to be cut off)
        if (got < 0 || length <= 0 || got > length) return null
        if (got < length) return false
        val opens = runCatching {
            val ex = android.media.MediaExtractor()
            try { with(QtMeta) { ex.setSource(c, uri) }; ex.trackCount > 0 } finally { ex.release() }
        }.getOrDefault(false)
        return if (opens) true else null
    }

    override fun ownPending(c: Context, before: Long): List<Uri> {
        return pendingIn(c, before, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, DIR) +
            pendingIn(c, before, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music/Klipp/")
    }

    private fun pendingIn(c: Context, before: Long, base: Uri, dir: String): List<Uri> {
        val where = "${MediaStore.MediaColumns.IS_PENDING}=1 AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DATE_ADDED}<?"
        return query(c, base, where, arrayOf(c.packageName, dir, before.toString()))?.use { cur ->
            buildList { while (cur.moveToNext()) add(android.content.ContentUris.withAppendedId(base, cur.getLong(0))) }
        }.orEmpty()
    }

    override fun delete(c: Context, uri: Uri) {
        if (uri.authority != MediaStore.AUTHORITY) check(android.provider.DocumentsContract.deleteDocument(c.contentResolver, uri)) { "the provider kept it" }
        else check(c.contentResolver.delete(uri, "${MediaStore.MediaColumns.IS_PENDING}=1", null) > 0) {
            "pending entry not removed"
        }
    }
}
