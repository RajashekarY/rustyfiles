package com.rustyfiles.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.rustyfiles.core.Failure
import com.rustyfiles.core.JobOutcome
import com.rustyfiles.core.JobProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.rustyfiles.core.Job as CoreJob

/** Work in Rust that is going on, as the screen and the notification show it. */
data class Running(val id: Int, @param:StringRes val title: Int, val progress: JobProgress, val cancel: () -> Unit) {
    /** 0..1, or null while the whole is not known. */
    val fraction get() = if (progress.totalBytes == 0uL) null else (progress.doneBytes.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f)
}

/** An archive that wants a password before the work can be done. */
class Locked(val name: String, val wrong: Boolean, val retry: (String) -> Unit)

/** The long work of the app. It belongs to the process, not to a screen: turning the phone or closing the app does not end it. */
object Jobs {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastId = 0
    private lateinit var app: Context

    fun init(context: Context) {
        app = context.applicationContext
    }

    private val _running = MutableStateFlow<List<Running>>(emptyList())
    val running: StateFlow<List<Running>> = _running

    /** What could not be done, until the user has seen it: the screen may not be there when a job ends. */
    val failures = MutableStateFlow<List<Failure>>(emptyList())
    val locked = MutableStateFlow<Locked?>(null)

    /** What there is to say about a job that ended well, until it was shown. */
    val news = MutableStateFlow<String?>(null)

    /** Counts up when a job has ended: what is on the screen may have changed on the disk. */
    val ended = MutableStateFlow(0)

    /** Shows work that goes on elsewhere (Ferry's), until [end] with the id it returns. */
    fun begin(@StringRes title: Int, current: String, total: ULong, cancel: () -> Unit) =
        begin(title, JobProgress(0uL, total, current), cancel)

    private fun begin(title: Int, progress: JobProgress, cancel: () -> Unit): Int {
        val id = synchronized(this) { ++lastId }
        _running.update { it + Running(id, title, progress, cancel) }
        // Not possible when the app has just gone to the background: the job runs all the same, only without a promise
        // from Android to leave the process alone.
        runCatching { app.startForegroundService(Intent(app, JobService::class.java)) }
        return id
    }

    fun progress(id: Int, done: ULong, total: ULong) =
        _running.update { all -> all.map { if (it.id == id) it.copy(progress = it.progress.copy(doneBytes = done, totalBytes = total)) else it } }

    /** [made]: new files, for the gallery and the like, which look into a list of the system's and not at the disk. */
    fun end(id: Int, made: List<String>) {
        if (made.isNotEmpty()) MediaScannerConnection.scanFile(app, made.toTypedArray(), null, null)
        _running.update { all -> all.filter { it.id != id } }
        ended.update { it + 1 }
    }

    fun start(context: Context, @StringRes title: Int, job: () -> CoreJob) = start(context, title, null, null) { job() }

    /** Work on the archive [name]: [job] is started again with the password the user gives when it needs one. */
    fun start(context: Context, @StringRes title: Int, name: String?, password: String?, job: (String?) -> CoreJob) {
        val work = job(password)
        val id = begin(title, work.progress(), work::cancel)
        scope.launch {
            var made = emptyList<String>()
            var outcome = work.outcome()
            while (outcome == null) {
                delay(150)
                val now = work.progress()
                _running.update { all -> all.map { if (it.id == id) it.copy(progress = now) else it } }
                outcome = work.outcome()
            }
            when (outcome) {
                is JobOutcome.Finished -> {
                    failures.update { it + outcome.failures }
                    made = outcome.made
                    // (the results are not always where the user is: a picture of the gallery is converted in its own folder)
                    val done = if (title == R.string.job_convert && made.isNotEmpty()) listOf(context.resources.getQuantityString(R.plurals.converted, made.size, made.size)) else emptyList()
                    (done + outcome.notes).takeIf { it.isNotEmpty() }?.let { news.value = it.joinToString("\n") }
                }
                is JobOutcome.PasswordNeeded ->
                    locked.value = Locked(name.orEmpty(), wrong = password != null) { start(context, title, name, it, job) }
                is JobOutcome.Cancelled -> {}
            }
            end(id, made)
        }
    }
}

/** Keeps the process alive while jobs run, and shows them in a notification. */
class JobService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lastStart = 0

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.job_channel), NotificationManager.IMPORTANCE_LOW))
        scope.launch {
            Jobs.running.collect { all ->
                // (nothing to do before the first start: see onStartCommand)
                if (lastStart == 0) return@collect
                if (all.isEmpty()) stopSelfResult(lastStart) else show(all)
                delay(500)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == CANCEL) Jobs.running.value.forEach { it.cancel() }
        // Android wants the notification for every start, also when the job is done by now
        show(Jobs.running.value)
        if (Jobs.running.value.isEmpty()) stopSelfResult(startId)
        return START_NOT_STICKY
    }

    /** Android 15 ends this kind of service after six hours; the job goes on as long as the process lives. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() = scope.cancel()

    private fun show(all: List<Running>) {
        val job = all.firstOrNull()
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 0, Intent(this, JobService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_folder)
            .setContentTitle(job?.let { getString(it.title) } ?: getString(R.string.app_name))
            .setContentText(job?.progress?.current)
            .setProgress(100, ((job?.fraction ?: 0f) * 100).toInt(), job?.fraction == null)
            .setContentIntent(open)
            .addAction(0, getString(R.string.cancel), cancel)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, 1, notification, type) }
    }

    private companion object {
        const val CHANNEL = "jobs"
        const val CANCEL = "cancel"
    }
}
