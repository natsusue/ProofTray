package org.prooftray.app.camera.task

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.prooftray.app.camera.DownloadStatus

internal data class TaskEdit<T>(val tasks: List<TransferTask>, val result: T)

internal class JournalFailure(cause: Exception) : IllegalStateException("无法保存导入任务记录", cause)

internal enum class TaskWrite { CHECKPOINT, ATTACH_OUTPUT, PREPARE, FINISH }

/** Identity is per attempt. Do not pass a bare task ID to callbacks which may outlive this execution. */
internal class TransferExecution internal constructor(
    val attempt: Long, val generation: Int, initial: TransferTask, private val store: TransferStore, local: Boolean
) {
    @Volatile var task: TransferTask = initial
        internal set
    @Volatile internal var finished = false
    internal val localRelease = if (local) CompletableDeferred<Unit>() else null
    internal var publishing = false
    internal var received = initial.output.synced
    internal var cancelInput: (() -> Unit)? = null

    fun checkCancelled() {
        if (finished || task.cancelRequested) throw CancellationException("导入已取消或任务已更换")
    }

    fun report(bytes: Long) = store.report(this, bytes)
    suspend fun checkpoint(next: TransferTask) = store.update(this, next, TaskWrite.CHECKPOINT)
    suspend fun attachOutput(next: TransferTask) = store.update(this, next, TaskWrite.ATTACH_OUTPUT)
    suspend fun preparePublication(next: TransferTask) = store.update(this, next, TaskWrite.PREPARE)
    suspend fun finish(next: TransferTask) = store.update(this, next, TaskWrite.FINISH)
}

/** The camera process is the single writer. File I/O, protocol commands and user decisions happen outside this lock. */
internal class TransferStore(
    private val journal: TransferPersistence, private val display: (List<TransferUiState>) -> Unit = {},
    private val onWriteFailure: (Exception) -> Unit = {}
) {
    private val lock = Mutex()
    private val progressLock = Any()
    private val records = MutableStateFlow<List<TransferTask>>(emptyList())
    val tasks = records.asStateFlow()
    private val active = mutableMapOf<String, TransferExecution>()
    @Volatile var hasClaims = false
        private set
    private var rows = emptyList<TransferUiState>()
    private var positions = emptyMap<String, Int>()
    private var flushAll = false
    private var sequence = 0L
    private var initialized = false

    suspend fun load(): Int = lock.withLock {
        if (initialized) return@withLock 0
        val restored = journal.load()
        val normalized = restored.tasks.map { task ->
            when {
                task.status == DownloadStatus.COMPLETED -> task
                task.cancelRequested || task.status == DownloadStatus.CANCELLED ->
                    task.copy(status = DownloadStatus.CANCELLED, cancelRequested = true, resume = ResumeAction.RETRY)
                task.status == DownloadStatus.RUNNING || task.status == DownloadStatus.QUEUED || task.sessionApproved -> task.waitForSource()
                else -> task
            }
        }
        if (normalized != restored.tasks) persist(normalized)
        publish(normalized)
        initialized = true
        restored.invalidRecords
    }

    /** Enqueue, confirm and history edits cannot steal an active task or create an ownerless RUNNING row. */
    suspend fun <T> edit(change: (List<TransferTask>) -> TaskEdit<T>): T = lock.withLock {
        check(initialized)
        val before = records.value
        val result = change(before)
        if (result.tasks !== before && result.tasks != before) {
            val next = result.tasks.associateBy { it.id }
            check(next.size == result.tasks.size)
            check(active.all { (id, execution) -> next[id] == execution.task })
            check(next.values.none { it.status == DownloadStatus.RUNNING && it.id !in active })
            persist(result.tasks)
            publish(result.tasks)
        }
        result.result
    }

    /** Compare and claim in one critical section, then hand off to the owning scheduler. */
    suspend fun <T> execute(
        expected: TransferTask, generation: Int, claim: TransferTask = expected, local: Boolean = false,
        allowed: () -> Boolean = { true }, cancelInput: (() -> Unit)? = null, action: suspend (TransferExecution) -> T
    ): T? {
        val execution = lock.withLock {
            check(initialized)
            val id = expected.id
            if (id in active || expected.status == DownloadStatus.COMPLETED || !allowed()) return null
            if (positions[id]?.let { records.value[it] } != expected) return null
            check(claim.id == id && expected.owner.accepts(claim.owner))
            if (!local) check(expected.canTransfer && claim.canTransfer && claim.owner.make != null)
            val running = if (local) expected else claim.copy(status = DownloadStatus.RUNNING, resume = ResumeAction.RETRY)
            val current = TransferExecution(++sequence, generation, running, this, local)
            current.cancelInput = cancelInput
            val next = if (local) null else replaced(running)
            if (next != null) persist(next, running)
            active[id] = current
            hasClaims = true
            if (next != null) publish(next, id)
            current
        }
        try {
            currentCoroutineContext().ensureActive()
            return action(execution)
        } finally {
            if (!execution.finished) withContext(NonCancellable) { abandon(execution) }
        }
    }

    /** Synchronous data callbacks publish live progress without holding up the next disk transaction. */
    internal fun report(execution: TransferExecution, bytes: Long) = synchronized(progressLock) {
        if (execution.finished || execution.task.cancelRequested || execution.publishing) return@synchronized
        execution.received = bytes
        val index = positions[execution.task.id] ?: return@synchronized
        rows = rows.toMutableList().apply { set(index, get(index).copy(received = bytes)) }
        display(rows)
    }

    internal suspend fun update(execution: TransferExecution, proposed: TransferTask, operation: TaskWrite) = lock.withLock {
        val current = execution.task
        if (active[current.id] !== execution) throw CancellationException("导入执行已更换")
        check(proposed.id == current.id && proposed.owner == current.owner)
        if (operation == TaskWrite.ATTACH_OUTPUT) {
            check(current.output.uri == null && proposed.output.uri != null && proposed.output.stamp != null)
        }
        // A confirmed cancellation between insert and first open must retain the newly acquired URI for cleanup.
        val next = if (operation == TaskWrite.ATTACH_OUTPUT && current.cancelRequested) {
            proposed.copy(cancelRequested = true, status = DownloadStatus.CANCELLED, message = "正在取消导入")
        } else proposed
        if (current.cancelRequested && next.status != DownloadStatus.CANCELLED && next.status != DownloadStatus.COMPLETED) {
            throw CancellationException("已取消导入")
        }
        if (operation == TaskWrite.PREPARE) check(!current.cancelRequested && next.needsPublication)
        if (operation == TaskWrite.FINISH) check(next.status != DownloadStatus.RUNNING)
        val changed = replaced(next)
        if (next != current) {
            try { persist(changed, next) }
            catch (failure: JournalFailure) {
                if (operation == TaskWrite.ATTACH_OUTPUT) execution.task = next.stoppedAfterJournalFailure(next.cancelRequested)
                throw failure
            }
        }
        synchronized(progressLock) {
            execution.task = next
            execution.received = next.output.synced
            if (operation == TaskWrite.PREPARE) execution.publishing = true
            if (operation == TaskWrite.FINISH) release(execution)
            publish(changed, next.id)
        }
    }

    suspend fun awaitInspection(id: String) {
        val release = lock.withLock { active[id]?.localRelease }
        release?.await()
    }

    /** Wait only for an inspection of this ID. A publisher already past PREPARE cannot be cancelled. */
    suspend fun cancel(id: String): TransferTask? {
        while (true) {
            var interrupt: (() -> Unit)? = null
            var stopped: TransferTask? = null
            val inspecting = lock.withLock {
                check(initialized)
                val task = positions[id]?.let { records.value[it] } ?: return null
                val current = active[id]
                if (task.status == DownloadStatus.COMPLETED || current?.publishing == true) return null
                current?.localRelease?.let { return@withLock it }
                val next = task.copy(status = if (current == null) DownloadStatus.CANCELLED else task.status,
                    output = if (current == null && task.output.uri == null) FileCheckpoint() else task.output,
                    cancelRequested = true, resume = ResumeAction.RETRY, message = if (current == null) "已取消" else "正在取消导入")
                val changed = replaced(next)
                persist(changed, next)
                if (current != null) {
                    current.task = next
                    interrupt = current.cancelInput
                    current.cancelInput = null
                } else stopped = next
                publish(changed, next.id)
                null
            }
            if (inspecting == null) {
                interrupt?.invoke()
                return stopped
            }
            inspecting.await()
        }
    }

    private suspend fun abandon(execution: TransferExecution) = lock.withLock {
        val task = execution.task
        if (active[task.id] !== execution) return@withLock
        val stopped = when {
            task.cancelRequested -> task.copy(status = DownloadStatus.CANCELLED, message = "已取消，未完成副本已保留")
            task.status == DownloadStatus.RUNNING -> task.waitForSource()
            else -> task
        }
        var next = replaced(stopped)
        try {
            if (next != records.value) persist(next, stopped)
        } catch (_: JournalFailure) {
            next = replaced(task.stoppedAfterJournalFailure(task.cancelRequested))
        } finally {
            synchronized(progressLock) {
                release(execution)
                publish(next, task.id)
            }
        }
    }

    private fun persist(tasks: List<TransferTask>, changed: TransferTask? = null) {
        try {
            if (changed == null || flushAll) journal.save(tasks) else journal.update(changed, tasks)
            flushAll = false
        } catch (failure: Exception) {
            // Include a stopped writer's last in-memory state in the next successful transaction.
            flushAll = true
            onWriteFailure(failure)
            throw JournalFailure(failure)
        }
    }

    private fun replaced(task: TransferTask) = records.value.toMutableList().apply { set(positions.getValue(task.id), task) }

    private fun release(execution: TransferExecution) {
        active.remove(execution.task.id)
        hasClaims = active.isNotEmpty()
        execution.cancelInput = null
        execution.finished = true
        execution.localRelease?.complete(Unit)
    }

    private fun publish(tasks: List<TransferTask>, changedId: String? = null) = synchronized(progressLock) {
        records.value = tasks
        if (changedId == null) {
            positions = tasks.withIndex().associate { it.value.id to it.index }
            rows = tasks.map { it.snapshot(active[it.id]?.received ?: it.output.synced) }
        } else {
            val index = positions.getValue(changedId)
            val task = tasks[index]
            val snapshot = task.snapshot(active[changedId]?.received ?: task.output.synced)
            rows = rows.toMutableList().apply { set(index, snapshot) }
        }
        display(rows)
    }
}
