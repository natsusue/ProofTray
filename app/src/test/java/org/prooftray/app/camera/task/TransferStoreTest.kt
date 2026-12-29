package org.prooftray.app.camera.task

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.migration.LegacyTransfers
import org.prooftray.app.camera.previousImport
import org.prooftray.app.domain.SavedCamera

class TransferStoreTest {
    private class MemoryJournal(var records: List<TransferTask>) : TransferPersistence {
        override fun load() = RestoredTransfers(records)
        override fun save(tasks: List<TransferTask>) { records = tasks }
        override fun update(task: TransferTask, tasks: List<TransferTask>) {
            val index = records.indexOfFirst { it.id == task.id }
            check(index >= 0)
            records = records.toMutableList().apply { set(index, task) }
            assertEquals(records, tasks)
        }
    }

    private val source = TransferOwner(CameraMake.NIKON, "saved", "body:11")

    @Test fun migrationDistinguishesUnverifiedProgressAndSyncedCheckpoints() {
        val legacy = LegacyTransfers(emptyList())
        val old = legacy.decode(previousImport())
        assertEquals(0L, old.output.synced)
        assertEquals(32L, old.output.candidate)
        assertNull(old.owner.make)
        assertEquals(DownloadStatus.WAITING, old.status)
        assertFalse(old.owner.accepts(source.copy(sourceId = "body:12")))

        val newer = legacy.decode(previousImport().put("preparedBytes", 0).put("outputStamp", "1/9")
            .put("progress", 91).put("sonyVersion", 4))
        assertEquals(32L, newer.output.synced)
        assertEquals(CameraMake.SONY, newer.owner.make)
        assertEquals(ResumeAction.CONFIRM_BATCH, newer.resume)
        assertEquals(newer, TransferRecordCodec.decode(JSONObject(TransferRecordCodec.encode(newer).toString())))
    }

    @Test fun previousBluetoothTasksMatchOneSerialOrRequireReselection() {
        val body = SavedCamera("nikon", CameraMake.NIKON, "Camera", "control", serial = "0011")
        val other = SavedCamera("sony", CameraMake.SONY, "Camera", "other", serial = "11")
        val row = previousImport().put("channel", "BLUETOOTH").put("variant", "CAMERA_JPEG")
        val matched = LegacyTransfers(listOf(body, other)).decode(row)
        assertEquals(TransferOwner(CameraMake.NIKON, "nikon", "body:11"), matched.owner)
        val duplicate = body.copy(id = "second")
        val ambiguous = LegacyTransfers(listOf(body, duplicate)).decode(row)
        assertEquals(ResumeAction.RESELECT, ambiguous.resume)
        assertFalse(ambiguous.canTransfer)
        assertFalse(ambiguous.canClearHistory)
    }

    @Test fun batchConfirmationCannotSurviveAnotherReconnectBeforeTheFirstClaim() = runBlocking {
        val manual = LegacyTransfers(emptyList()).decode(previousImport().put("sonyVersion", 1))
        val confirmed = manual.copy(resume = ResumeAction.RECONNECT)
        val store = TransferStore(MemoryJournal(listOf(confirmed)))
        store.load()
        assertEquals(ResumeAction.CONFIRM_BATCH, store.tasks.value.single().resume)
    }

    @Test fun onlyOneOwnerCanWriteAndAnOldCallbackCannotFinishANewAttempt() = runBlocking {
        val queued = LegacyTransfers(emptyList()).decode(previousImport()).copy(owner = source, output = FileCheckpoint())
        val journal = MemoryJournal(listOf(queued))
        var displayed = emptyList<TransferUiState>()
        val store = TransferStore(journal, display = { displayed = it })
        store.load()
        lateinit var previous: TransferExecution
        store.execute(queued, 10) { first ->
            previous = first
            assertTrue(store.hasClaims)
            assertNull(store.execute<Unit>(first.task, 10) { error("second writer") })
            first.report(89)
            assertEquals(89L, displayed.single().received)
            assertEquals(0L, journal.records.single().output.synced)
            first.finish(queued)
        }
        store.execute(queued, 11) { second ->
            previous.report(123)
            assertEquals(0L, displayed.single().received)
            try {
                previous.finish(queued)
                error("late result accepted")
            } catch (_: CancellationException) { /* Expected. */ }
            assertTrue(second.attempt > previous.attempt)
            assertEquals(DownloadStatus.RUNNING, journal.records.single().status)
            second.finish(queued)
        }
        assertFalse(store.hasClaims)
        assertEquals(queued, journal.records.single())
    }

    @Test fun deletingHistoryCannotMoveACheckpointToAnotherRow() = runBlocking {
        val task = LegacyTransfers(emptyList()).decode(previousImport()).copy(owner = source, output = FileCheckpoint())
        val ended = task.copy(id = "old", status = DownloadStatus.COMPLETED)
        val journal = MemoryJournal(listOf(ended, task))
        var ui = emptyList<TransferUiState>()
        val store = TransferStore(journal, display = { ui = it })
        store.load()
        store.execute(task, 8) { writer ->
            store.edit { tasks -> TaskEdit(tasks.filterNot { it.canClearHistory }, Unit) }
            writer.report(7)
            assertEquals(7L, ui.single().received)
            writer.finish(task.copy(message = "retry"))
        }
        assertEquals(task.id, journal.records.single().id)
        assertEquals("retry", ui.single().message)
    }

    @Test fun cancellationAndPublicationCannotBothOwnTheFile() = runBlocking {
        val queued = LegacyTransfers(emptyList()).decode(previousImport()).copy(owner = source, output = FileCheckpoint())
        val store = TransferStore(MemoryJournal(listOf(queued)))
        store.load()
        store.execute(queued, 1) { execution ->
            execution.preparePublication(execution.task.copy(output = FileCheckpoint("content://media/4", "1/9", 128, 128)))
            assertNull(store.cancel(queued.id))
            assertFalse(execution.task.cancelRequested)
            execution.finish(execution.task.copy(status = DownloadStatus.COMPLETED))
        }
        assertEquals(DownloadStatus.COMPLETED, store.tasks.value.single().status)
    }

    @Test fun cancellationBetweenInsertAndOpenKeepsTheNewRowAndInterruptsOnlyItsSocket() = runBlocking {
        val queued = LegacyTransfers(emptyList()).decode(previousImport()).copy(owner = source, output = FileCheckpoint())
        val store = TransferStore(MemoryJournal(listOf(queued)))
        store.load()
        var interrupted = 0
        store.execute(queued, 9, cancelInput = { interrupted++ }) { execution ->
            val proposed = execution.task.copy(output = FileCheckpoint("content://media/8", "3/5"))
            assertNull(store.cancel(queued.id))
            execution.attachOutput(proposed)
            assertEquals(1, interrupted)
            assertTrue(execution.task.cancelRequested)
            assertEquals(DownloadStatus.CANCELLED, execution.task.status)
            assertEquals(proposed.output, execution.task.output)
            assertNull(execution.task.snapshot().outputUri)
            execution.finish(execution.task)
        }
        assertTrue(store.tasks.value.single().snapshot().cleanupAvailable)
    }
}
