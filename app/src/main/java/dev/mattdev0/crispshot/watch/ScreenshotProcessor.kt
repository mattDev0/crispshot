package dev.mattdev0.crispshot.watch

import dev.mattdev0.crispshot.data.LogEntry
import dev.mattdev0.crispshot.media.BackupMetadata
import dev.mattdev0.crispshot.media.MediaRow
import dev.mattdev0.crispshot.media.RestoreResult
import dev.mattdev0.crispshot.media.WriteResult
import dev.mattdev0.crispshot.policy.Decision
import dev.mattdev0.crispshot.policy.HdPolicy
import dev.mattdev0.crispshot.policy.ScalePlan
import dev.mattdev0.crispshot.policy.ProcessedSize
import dev.mattdev0.crispshot.policy.ScreenshotFilter
import dev.mattdev0.crispshot.policy.ScreenshotSource
import dev.mattdev0.crispshot.policy.SkipReason
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Minimal MediaStore query interface for [ScreenshotProcessor]. */
interface ScreenshotStore {
    fun queryById(id: Long): MediaRow?
    fun queryRecent(sinceEpochSec: Long, sources: List<ScreenshotSource>): List<MediaRow>
}

/** Minimal write interface for [ScreenshotProcessor]. */
interface ProcessorWriter {
    suspend fun process(row: MediaRow, plan: ScalePlan): WriteResult

    /** Puts the original back; [beforeWrite] runs once the backup is found, before the file is touched. */
    suspend fun restore(
        mediaId: Long,
        currentRow: MediaRow? = null,
        beforeWrite: suspend (BackupMetadata) -> Unit = {},
    ): RestoreResult

    /** Repairs files left half-written by an earlier run; returns how many were put back. */
    suspend fun recoverInterrupted(): Int
}

/** Settings and policy state interface for [ScreenshotProcessor]. */
interface ProcessorState {
    suspend fun isEnabled(): Boolean
    suspend fun getPolicy(): HdPolicy
    suspend fun getProcessed(): Map<Long, ProcessedSize>
    suspend fun markProcessed(mediaId: Long, size: ProcessedSize)
    suspend fun appendLog(entry: LogEntry)
    suspend fun markRestored(mediaId: Long)
}

/**
 * Per-batch screenshot processor shared by [ScreenshotJobService], the app's Restore button and JVM
 * unit tests. Batches, restores and recovery run one at a time, so each sees the others' records.
 */
class ScreenshotProcessor(
    private val store: ScreenshotStore,
    private val writer: ProcessorWriter,
    private val state: ProcessorState,
    private val delayFn: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val logInfo: (String) -> Unit = {},
    private val logWarn: (String) -> Unit = {},
) {
    private val lock = Mutex()

    /** Processes specific media [ids], or scans recent screenshots when [ids] is null. */
    suspend fun processIds(ids: List<Long>?): Unit = lock.withLock {
        recoverLocked()

        if (!state.isEnabled()) {
            logInfo("processor skipped: Auto-HD disabled")
            return@withLock
        }

        val policy = state.getPolicy()
        val processed = state.getProcessed().toMutableMap()

        if (ids == null) {
            val sinceEpochSec = clockSec() - policy.recentWindowSec
            val rows = store.queryRecent(sinceEpochSec, policy.sources)
            for (row in rows) {
                isolate(row.id) { handleCandidate(row, policy, processed) }
            }
            return@withLock
        }

        for (id in ids.distinct()) {
            isolate(id) {
                val row = store.queryById(id)
                if (row != null) handleCandidate(row, policy, processed)
            }
        }
    }

    /** Repairs screenshots left half-written by an earlier run (see [ProcessorWriter.recoverInterrupted]). */
    suspend fun recoverInterrupted(): Int = lock.withLock { recoverLocked() }

    /**
     * Puts the original of [mediaId] back. The original's size is recorded before the file is written,
     * because the write itself triggers the job, which must then see it as already handled rather than
     * as a new edit to enlarge. If the restore fails, the earlier record is put back. Errors come
     * back as [RestoreResult.Failure] rather than being thrown at the caller.
     */
    suspend fun restore(mediaId: Long): RestoreResult = lock.withLock {
        try {
            restoreLocked(mediaId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarn("restore failed for id=$mediaId: ${e.message ?: e::class.java.simpleName}")
            RestoreResult.Failure(e.message ?: e::class.java.simpleName)
        }
    }

    private suspend fun restoreLocked(mediaId: Long): RestoreResult {
        val previous = state.getProcessed()[mediaId]
        var recorded = false
        val result = writer.restore(mediaId, store.queryById(mediaId)) { original ->
            state.markProcessed(mediaId, ProcessedSize(original.width, original.height))
            recorded = true
        }
        when (result) {
            is RestoreResult.Success -> state.markRestored(mediaId)
            is RestoreResult.Failure -> if (recorded && previous != null) state.markProcessed(mediaId, previous)
        }
        return result
    }

    private suspend fun recoverLocked(): Int {
        val repaired = try {
            writer.recoverInterrupted()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarn("recovery failed: ${e.message ?: e::class.java.simpleName}")
            0
        }
        if (repaired > 0) logInfo("recovery put back $repaired half-written screenshot(s)")
        return repaired
    }

    /** Keeps an error on one screenshot (for example a settings write on a full disk) from stopping the batch. */
    private inline fun isolate(id: Long, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logWarn("error on id=$id: ${e.message ?: e::class.java.simpleName}")
        }
    }

    private suspend fun handleCandidate(
        initialRow: MediaRow,
        policy: HdPolicy,
        processed: MutableMap<Long, ProcessedSize>,
    ) {
        var row = initialRow
        var decision = ScreenshotFilter.evaluate(row, clockSec(), policy, processed)

        // Short single re-query when a matching screenshot is still pending or populating dims.
        if (shouldRequeryOnce(row, decision)) {
            delayFn(PENDING_REQUERY_DELAY_MS)
            row = store.queryById(row.id) ?: return
            decision = ScreenshotFilter.evaluate(row, clockSec(), policy, processed)
        }

        when (decision) {
            is Decision.Skip -> {
                logInfo("skipped id=${row.id} name=${row.displayName} reason=${decision.reason}")
            }
            is Decision.Process -> {
                when (val result = writer.process(row, decision.plan)) {
                    is WriteResult.Success -> {
                        val size = ProcessedSize(result.newWidth, result.newHeight)
                        processed[row.id] = size
                        state.markProcessed(row.id, size)
                        state.appendLog(
                            LogEntry(
                                mediaId = result.mediaId,
                                displayName = result.displayName,
                                oldWidth = result.oldWidth,
                                oldHeight = result.oldHeight,
                                newWidth = result.newWidth,
                                newHeight = result.newHeight,
                                elapsedMs = result.elapsedMs,
                                writePath = result.pathUsed,
                                timestampMs = clockMs(),
                            ),
                        )
                        logInfo(
                            "processed id=${result.mediaId} name=${result.displayName} " +
                                "${result.oldWidth}x${result.oldHeight}->${result.newWidth}x${result.newHeight} " +
                                "in ${result.elapsedMs}ms " +
                                "(decode=${result.decodeMs}ms encode=${result.encodeMs}ms write=${result.writeMs}ms " +
                                "verify=${result.verifyMs}ms rescan=${result.rescanMs}ms total=${result.elapsedMs}ms) " +
                                "path=${result.pathUsed} owner=${row.ownerPackageName ?: "unknown"}",
                        )
                    }
                    is WriteResult.Failure -> {
                        logWarn(
                            "failed id=${result.mediaId} name=${result.displayName} " +
                                "restored=${result.restoredFromBackup} reason=${result.reason}",
                        )
                        // Don't retry this version of the file: rolling back is itself a change that
                        // triggers the job again. An edit (a new size) is still handled.
                        val size = ProcessedSize(row.width, row.height)
                        processed[row.id] = size
                        state.markProcessed(row.id, size)
                        state.appendLog(
                            LogEntry(
                                mediaId = row.id,
                                displayName = row.displayName,
                                oldWidth = row.width,
                                oldHeight = row.height,
                                newWidth = decision.plan.targetWidth,
                                newHeight = decision.plan.targetHeight,
                                elapsedMs = 0L,
                                writePath = null,
                                timestampMs = clockMs(),
                                failure = result.reason,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun shouldRequeryOnce(row: MediaRow, decision: Decision): Boolean {
        if (decision !is Decision.Skip) return false
        if (decision.reasonCode == SkipReason.PENDING) return true
        return decision.reasonCode == SkipReason.POLICY_SKIPPED && row.width <= 0 && row.height <= 0
    }

    companion object {
        const val PENDING_REQUERY_DELAY_MS = 400L
    }
}
