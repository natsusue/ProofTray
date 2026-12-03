package org.prooftray.app.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Only app-created, flat share batches live here. Receivers can continue reading after the chooser returns. */
internal object PhotoShareCache {
    private const val JOB_ID = 0x505453
    internal val graceMillis = TimeUnit.HOURS.toMillis(1)
    private val batchName = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
    private val held = ConcurrentHashMap.newKeySet<File>()
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun reserve(context: Context): File = File(File(context.cacheDir, "shared-photos"), UUID.randomUUID().toString()).also { held.add(it) }

    fun create(context: Context, batch: File) {
        check(batch in held && batch.mkdirs()) { "无法创建分享缓存" }
        maintainSchedule(context)
    }

    fun touch(batch: File) {
        try {
            if (!batch.setLastModified(System.currentTimeMillis())) Log.w("ProofTray.Share", "Unable to renew share cache timestamp")
        } catch (error: RuntimeException) { Log.w("ProofTray.Share", "Unable to renew share cache timestamp", error) }
    }

    fun release(context: Context, batch: File, discard: Boolean = false) {
        val app = context.applicationContext
        io.launch {
            try {
                if (discard) removeBatch(batch) else touch(batch)
            } catch (error: Exception) { Log.w("ProofTray.Share", "Unable to release share cache", error) }
            finally {
                held.remove(batch)
                if (discard) maintainSchedule(app)
            }
        }
    }

    fun sweep(context: Context) {
        val root = File(context.cacheDir, "shared-photos")
        try {
            expireBatches(root, System.currentTimeMillis(), held)
            maintainSchedule(context)
        } catch (error: Exception) { Log.w("ProofTray.Share", "Unable to sweep share cache", error) }
    }

    internal fun expireBatches(root: File, now: Long, protectedBatches: Set<File>) {
        root.listFiles()?.forEach { batch ->
            if (batch.name.matches(batchName) && batch.isDirectory && !Files.isSymbolicLink(batch.toPath()) && batch !in protectedBatches &&
                batch.lastModified() <= now - graceMillis) removeBatch(batch)
        }
    }

    private fun removeBatch(batch: File) {
        batch.listFiles()?.forEach { if (it.isFile) it.delete() }
        batch.delete()
    }

    @Synchronized
    private fun maintainSchedule(context: Context) {
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val pending = scheduler.getPendingJob(JOB_ID)
            if (held.isEmpty() && File(context.cacheDir, "shared-photos").list().isNullOrEmpty()) {
                if (pending != null) scheduler.cancel(JOB_ID)
            } else if (pending == null) {
                val job = JobInfo.Builder(JOB_ID, ComponentName(context, ShareCacheCleanupService::class.java))
                    .setPeriodic(TimeUnit.MINUTES.toMillis(30)).build()
                if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w("ProofTray.Share", "Cache cleanup scheduling deferred")
            }
        } catch (error: RuntimeException) { Log.w("ProofTray.Share", "Cache cleanup scheduling unavailable", error) }
    }
}

class ShareCacheCleanupService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            withContext(Dispatchers.IO) { PhotoShareCache.sweep(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { work?.cancel(); return true }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
