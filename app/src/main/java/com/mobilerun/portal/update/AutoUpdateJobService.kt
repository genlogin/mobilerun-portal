package com.mobilerun.portal.update

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import com.mobilerun.portal.BuildConfig
import com.mobilerun.portal.genfarmer.A11yGrantHeal

class AutoUpdateJobService : JobService() {

    @Volatile
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        worker = Thread({
            try {
                A11yGrantHeal.ensure(applicationContext)
                val update = UpdateChecker.checkBlocking(applicationContext)
                if (update == null) {
                    Log.i(TAG, "no update (installed ${BuildConfig.VERSION_CODE})")
                } else if (UpdateChecker.isUpdateInstallInProgress()) {
                    Log.i(TAG, "install already in progress, skipping ${update.versionCode}")
                } else {
                    Log.i(TAG, "update ${update.versionCode} found, installing")
                    UpdateChecker.installBlocking(applicationContext, update)
                }
            } catch (e: Exception) {
                Log.w(TAG, "auto-update failed: ${e.message}")
            } finally {
                scheduleNext(applicationContext)
                jobFinished(params, false)
            }
        }, "GenAgentAutoUpdate").also { it.start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        return !UpdateChecker.isUpdateInstallInProgress()
    }

    class Trigger : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                -> schedule(context, runNow = true)
            }
        }
    }

    companion object {
        private const val TAG = "GenAgent/AutoUpdate"
        private const val PERIODIC_JOB_ID = 0x6E4A01
        private const val ONESHOT_JOB_ID = 0x6E4A02
        private const val NEXT_JOB_ID = 0x6E4A03

        private val intervalMs: Long
            get() = BuildConfig.UPDATE_INTERVAL_MINUTES * 60_000L

        /**
         * Chu kỳ chính: chuỗi job một lần, mỗi job chạy xong đặt job kế sau [intervalMs]
         * (JobScheduler không cho job định kỳ dưới 15 phút). Job định kỳ ≥15 phút giữ lại làm
         * lưới an toàn nếu chuỗi bị đứt.
         */
        fun schedule(context: Context, runNow: Boolean = false) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(context, AutoUpdateJobService::class.java)
            val periodMs = maxOf(intervalMs, JobInfo.getMinPeriodMillis())

            val existing = scheduler.getPendingJob(PERIODIC_JOB_ID)
            if (existing == null || existing.intervalMillis != periodMs) {
                scheduler.schedule(
                    JobInfo.Builder(PERIODIC_JOB_ID, component)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPeriodic(periodMs)
                        .setPersisted(true)
                        .build(),
                )
                Log.i(TAG, "scheduled fallback periodic update check every ${periodMs / 60_000L} min")
            }

            if (scheduler.getPendingJob(NEXT_JOB_ID) == null) {
                scheduleNext(context)
            }

            if (runNow) {
                scheduler.schedule(
                    JobInfo.Builder(ONESHOT_JOB_ID, component)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setMinimumLatency(60_000L)
                        .setOverrideDeadline(5 * 60_000L)
                        .build(),
                )
            }
        }

        /** Đặt (hoặc dời) lần kiểm tra kế tiếp sau [intervalMs]. */
        fun scheduleNext(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            scheduler.schedule(
                JobInfo.Builder(NEXT_JOB_ID, ComponentName(context, AutoUpdateJobService::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setMinimumLatency(intervalMs)
                    .setOverrideDeadline(intervalMs + 60_000L)
                    .setPersisted(true)
                    .build(),
            )
        }
    }
}
