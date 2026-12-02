package com.apsconnect.autodial

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/** Periodic, persisted catch-up; Android chooses the actual execution time. */
class RecordingCatchupJob : JobService() {
    @Volatile private var currentRun: Any? = null
    @Volatile private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!eligible(this)) return false
        val run = Any()
        currentRun = run
        val thread = Thread {
            try {
                if (currentRun === run && eligible(this)) CallLogReporter.syncCallLogBlocking(applicationContext)
            } catch (error: Exception) {
                Log.w("RecordingCatchupJob", "Catch-up failed: ${error.javaClass.simpleName}")
            } finally {
                if (currentRun === run) {
                    currentRun = null
                    jobFinished(params, false)
                    worker = null
                }
            }
        }
        worker = thread
        thread.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        currentRun = null
        worker?.interrupt()
        worker = null
        return false // periodic scheduling remains; do not spin on a missing or ambiguous file
    }

    companion object {
        private const val JOB_ID = 0x41505352
        private const val PERIOD_MS = 15L * 60 * 1000

        private fun eligible(context: Context): Boolean =
            RecordingSync.enabled(context) && RecordingSync.folderReady(context) &&
                context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

        fun schedule(context: Context) {
            val jobs = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            RecordingSync.ensureConsentEpoch(context)
            if (!eligible(context)) { jobs.cancel(JOB_ID); return }
            // Do not reset an existing periodic job on each Activity resume.
            if (jobs.allPendingJobs.any { it.id == JOB_ID }) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, RecordingCatchupJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(PERIOD_MS)
                .build()
            if (jobs.schedule(info) != JobScheduler.RESULT_SUCCESS) {
                Log.w("RecordingCatchupJob", "Could not schedule catch-up")
            }
        }
    }
}
