package dev.mattdev0.crispshot.watch

import dev.mattdev0.crispshot.data.LogEntry
import dev.mattdev0.crispshot.media.BackupMetadata
import dev.mattdev0.crispshot.media.MediaRow
import dev.mattdev0.crispshot.media.RestoreResult
import dev.mattdev0.crispshot.media.WritePath
import dev.mattdev0.crispshot.media.WriteResult
import dev.mattdev0.crispshot.policy.HdPolicy
import dev.mattdev0.crispshot.policy.ProcessedSize
import dev.mattdev0.crispshot.policy.ScalePlan
import dev.mattdev0.crispshot.policy.ScreenshotSource
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotProcessorTest {
    private val nowSec = 1_760_000_000L

    private fun sampleRow(
        id: Long = 10L,
        isPending: Int = 0,
        width: Int = 1080,
        height: Int = 2400,
    ) = MediaRow(
        id = id,
        displayName = "Screenshot_$id.png",
        relativePath = "Pictures/Screenshots/",
        width = width,
        height = height,
        mimeType = "image/png",
        dateAddedSec = nowSec - 2L,
        dateModifiedSec = nowSec - 2L,
        isPending = isPending,
    )

    private class FakeStore(
        private val rowsById: MutableMap<Long, MutableList<MediaRow>> = mutableMapOf(),
        var recentRows: List<MediaRow> = emptyList(),
        val throwFor: Set<Long> = emptySet(),
    ) : ScreenshotStore {
        var queryRecentCalls = 0

        fun enqueueRow(id: Long, vararg sequence: MediaRow) {
            rowsById[id] = sequence.toMutableList()
        }

        override fun queryById(id: Long): MediaRow? {
            if (id in throwFor) throw IllegalStateException("simulated query failure for $id")
            val list = rowsById[id] ?: return null
            if (list.isEmpty()) return null
            return if (list.size > 1) list.removeAt(0) else list.first()
        }

        override fun queryRecent(sinceEpochSec: Long, sources: List<ScreenshotSource>): List<MediaRow> {
            queryRecentCalls++
            return recentRows
        }
    }

    private class FakeWriter(
        private val failIds: Set<Long> = emptySet(),
        private val restoreFails: Boolean = false,
        /** Called when the restore would start writing, after `beforeWrite`. */
        private val onRestoreWrite: () -> Unit = {},
    ) : ProcessorWriter {
        val writtenIds = mutableListOf<Long>()
        val restoredIds = mutableListOf<Long>()
        var recoverCalls = 0

        override suspend fun process(row: MediaRow, plan: ScalePlan): WriteResult {
            writtenIds.add(row.id)
            if (row.id in failIds) {
                return WriteResult.Failure(row.id, row.displayName, "simulated verify failure", restoredFromBackup = true)
            }
            return WriteResult.Success(
                mediaId = row.id,
                displayName = row.displayName,
                oldWidth = row.width,
                oldHeight = row.height,
                newWidth = plan.targetWidth,
                newHeight = plan.targetHeight,
                elapsedMs = 450L,
                pathUsed = WritePath.MEDIASTORE,
            )
        }

        override suspend fun restore(
            mediaId: Long,
            currentRow: MediaRow?,
            beforeWrite: suspend (BackupMetadata) -> Unit,
        ): RestoreResult {
            val meta = BackupMetadata(
                mediaId = mediaId,
                displayName = "Screenshot_$mediaId.png",
                relativePath = "Pictures/Screenshots/",
                dataPath = null,
                mimeType = "image/png",
                width = 1080,
                height = 2400,
                sizeBytes = 100L,
                dateModifiedSec = 0L,
                backedUpAtMs = 0L,
                backupFileName = "$mediaId.png",
            )
            beforeWrite(meta)
            onRestoreWrite()
            if (restoreFails) return RestoreResult.Failure("simulated write failure")
            restoredIds.add(mediaId)
            return RestoreResult.Success(meta, WritePath.MEDIASTORE)
        }

        override suspend fun recoverInterrupted(): Int {
            recoverCalls++
            return 0
        }
    }

    private class FakeState(
        var enabled: Boolean = true,
        val policy: HdPolicy = HdPolicy(),
        val processed: MutableMap<Long, ProcessedSize> = mutableMapOf(),
    ) : ProcessorState {
        val logs = mutableListOf<LogEntry>()
        val restored = mutableListOf<Long>()
        var failMarkProcessed = false

        override suspend fun isEnabled(): Boolean = enabled
        override suspend fun getPolicy(): HdPolicy = policy
        override suspend fun getProcessed(): Map<Long, ProcessedSize> = processed.toMap()
        override suspend fun markProcessed(mediaId: Long, size: ProcessedSize) {
            if (failMarkProcessed) throw IOException("simulated disk full")
            processed[mediaId] = size
        }

        override suspend fun appendLog(entry: LogEntry) {
            logs.add(entry)
        }

        override suspend fun markRestored(mediaId: Long) {
            restored.add(mediaId)
        }
    }

    @Test
    fun nullIds_runsRecentScanAndProcessesEligibleRows() = runTest {
        val store = FakeStore(recentRows = listOf(sampleRow(id = 201L)))
        val writer = FakeWriter()
        val state = FakeState()
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = state,
            delayFn = {},
            clockSec = { nowSec },
            clockMs = { nowSec * 1000L },
        )

        processor.processIds(null)

        assertEquals(1, store.queryRecentCalls)
        assertEquals(listOf(201L), writer.writtenIds)
        assertTrue(201L in state.processed)
        assertEquals(1, state.logs.size)
    }

    @Test
    fun pendingRowStillPendingAfterRequery_isSkippedWithoutWriteOrMarkingProcessed() = runTest {
        val store = FakeStore().apply {
            enqueueRow(301L, sampleRow(id = 301L, isPending = 1), sampleRow(id = 301L, isPending = 1))
        }
        val writer = FakeWriter()
        val state = FakeState()
        val delays = mutableListOf<Long>()
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = state,
            delayFn = { delays.add(it) },
            clockSec = { nowSec },
        )

        processor.processIds(listOf(301L))

        assertEquals(listOf(ScreenshotProcessor.PENDING_REQUERY_DELAY_MS), delays)
        assertTrue(writer.writtenIds.isEmpty())
        assertTrue(state.processed.isEmpty())
        assertTrue(state.logs.isEmpty())
    }

    @Test
    fun pendingRowClearedOnRequery_isProcessedInSameJob() = runTest {
        val store = FakeStore().apply {
            enqueueRow(302L, sampleRow(id = 302L, isPending = 1), sampleRow(id = 302L, isPending = 0))
        }
        val writer = FakeWriter()
        val state = FakeState()
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = state,
            delayFn = {},
            clockSec = { nowSec },
            clockMs = { nowSec * 1000L },
        )

        processor.processIds(listOf(302L))

        assertEquals(listOf(302L), writer.writtenIds)
        assertTrue(302L in state.processed)
        assertEquals(1, state.logs.size)
    }

    @Test
    fun alreadyProcessedAtSameSize_isSkippedWithoutWrite() = runTest {
        val store = FakeStore().apply {
            enqueueRow(401L, sampleRow(id = 401L))
        }
        val writer = FakeWriter()
        val state = FakeState(processed = mutableMapOf(401L to ProcessedSize(1080, 2400)))
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = state,
            delayFn = {},
            clockSec = { nowSec },
        )

        processor.processIds(listOf(401L))

        assertTrue(writer.writtenIds.isEmpty())
        assertTrue(state.logs.isEmpty())
    }

    @Test
    fun successfulRow_marksProcessedAndAppendsLog() = runTest {
        val store = FakeStore().apply {
            enqueueRow(501L, sampleRow(id = 501L))
        }
        val writer = FakeWriter()
        val state = FakeState()
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = state,
            delayFn = {},
            clockSec = { nowSec },
            clockMs = { 9_999L },
        )

        processor.processIds(listOf(501L, 501L))

        assertEquals(listOf(501L), writer.writtenIds)
        assertEquals(mapOf(501L to ProcessedSize(2160, 4800)), state.processed)
        assertEquals(1, state.logs.size)
        assertEquals(2160, state.logs.first().newWidth)
        assertEquals(4800, state.logs.first().newHeight)
        assertEquals(9_999L, state.logs.first().timestampMs)
    }

    @Test
    fun cropSavedOverProcessedScreenshot_isEnlargedAgain() = runTest {
        val store = FakeStore().apply {
            enqueueRow(601L, sampleRow(id = 601L, width = 1080, height = 564))
        }
        val writer = FakeWriter()
        val state = FakeState(processed = mutableMapOf(601L to ProcessedSize(2160, 4800)))
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = state,
            delayFn = {},
            clockSec = { nowSec },
        )

        processor.processIds(listOf(601L))

        assertEquals(listOf(601L), writer.writtenIds)
    }

    @Test
    fun processIds_repairsInterruptedWritesFirst() = runTest {
        val writer = FakeWriter()
        val processor = ScreenshotProcessor(FakeStore(), writer, FakeState(), delayFn = {}, clockSec = { nowSec })

        processor.processIds(listOf(1L))

        assertEquals(1, writer.recoverCalls)
    }

    @Test
    fun errorOnOneScreenshot_doesNotStopTheBatch() = runTest {
        val store = FakeStore(throwFor = setOf(701L)).apply {
            enqueueRow(702L, sampleRow(id = 702L))
        }
        val writer = FakeWriter()
        val warnings = mutableListOf<String>()
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = FakeState(),
            delayFn = {},
            clockSec = { nowSec },
            logWarn = { warnings.add(it) },
        )

        processor.processIds(listOf(701L, 702L))

        assertEquals(listOf(702L), writer.writtenIds)
        assertTrue(warnings.any { "701" in it })
    }

    @Test
    fun settingsWriteFailing_isContainedToThatScreenshot() = runTest {
        val store = FakeStore().apply {
            enqueueRow(711L, sampleRow(id = 711L))
            enqueueRow(712L, sampleRow(id = 712L))
        }
        val writer = FakeWriter()
        val state = FakeState().apply { failMarkProcessed = true }
        val processor = ScreenshotProcessor(store, writer, state, delayFn = {}, clockSec = { nowSec })

        processor.processIds(listOf(711L, 712L))

        assertEquals(listOf(711L, 712L), writer.writtenIds)
    }

    @Test
    fun failedWrite_isLoggedAndNotRetriedAtTheSameSize() = runTest {
        val store = FakeStore().apply {
            enqueueRow(801L, sampleRow(id = 801L))
        }
        val writer = FakeWriter(failIds = setOf(801L))
        val state = FakeState()
        val processor = ScreenshotProcessor(store, writer, state, delayFn = {}, clockSec = { nowSec }, clockMs = { 5L })

        processor.processIds(listOf(801L))
        // The rollback's own MediaStore change triggers the job again.
        processor.processIds(listOf(801L))

        assertEquals(listOf(801L), writer.writtenIds)
        assertEquals(ProcessedSize(1080, 2400), state.processed[801L])
        assertEquals(1, state.logs.size)
        val entry = state.logs.single()
        assertEquals("simulated verify failure", entry.failure)
        assertNull(entry.writePath)
        assertEquals(5L, entry.timestampMs)
    }

    @Test
    fun restore_recordsOriginalSizeBeforeWritingAndMarksRestored() = runTest {
        val state = FakeState(processed = mutableMapOf(901L to ProcessedSize(2160, 4800)))
        var recordAtWrite: ProcessedSize? = null
        val writer = FakeWriter(onRestoreWrite = { recordAtWrite = state.processed[901L] })
        val processor = ScreenshotProcessor(FakeStore(), writer, state, delayFn = {}, clockSec = { nowSec })

        val result = processor.restore(901L)

        assertTrue(result is RestoreResult.Success)
        assertEquals(ProcessedSize(1080, 2400), recordAtWrite)
        assertEquals(ProcessedSize(1080, 2400), state.processed[901L])
        assertEquals(listOf(901L), state.restored)
    }

    @Test
    fun restore_thatFails_putsTheEarlierRecordBack() = runTest {
        val state = FakeState(processed = mutableMapOf(902L to ProcessedSize(2160, 4800)))
        val writer = FakeWriter(restoreFails = true)
        val processor = ScreenshotProcessor(FakeStore(), writer, state, delayFn = {}, clockSec = { nowSec })

        val result = processor.restore(902L)

        assertTrue(result is RestoreResult.Failure)
        assertEquals(ProcessedSize(2160, 4800), state.processed[902L])
        assertTrue(state.restored.isEmpty())
    }

    @Test
    fun restore_errorIsReportedAsFailureNotThrown() = runTest {
        val processor = ScreenshotProcessor(
            FakeStore(throwFor = setOf(904L)),
            FakeWriter(),
            FakeState(),
            delayFn = {},
            clockSec = { nowSec },
        )

        val result = processor.restore(904L)

        assertTrue(result is RestoreResult.Failure)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restore_waitsForTheRunningBatch() = runTest {
        val gate = CompletableDeferred<Unit>()
        val store = FakeStore().apply {
            enqueueRow(903L, sampleRow(id = 903L, isPending = 1), sampleRow(id = 903L))
        }
        val writer = FakeWriter()
        val processor = ScreenshotProcessor(
            store = store,
            writer = writer,
            state = FakeState(),
            delayFn = { gate.await() }, // the batch pauses in its pending re-query
            clockSec = { nowSec },
        )

        launch { processor.processIds(listOf(903L)) }
        runCurrent()
        launch { processor.restore(903L) }
        runCurrent()
        assertTrue(writer.restoredIds.isEmpty())

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(903L), writer.writtenIds)
        assertEquals(listOf(903L), writer.restoredIds)
    }
}
