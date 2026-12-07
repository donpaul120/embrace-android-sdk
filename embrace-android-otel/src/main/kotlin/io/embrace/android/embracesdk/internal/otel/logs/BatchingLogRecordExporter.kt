package io.embrace.android.embracesdk.internal.otel.logs

import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Batches live logs for the external exporters, so each log is not sent as its own export request.
 *
 * Embrace's live log pipeline hands logs over one at a time. Without this, every log would be one OTLP request. A
 * user-supplied batching processor (e.g. OTel Java's `BatchLogRecordProcessor`) is not an option for crash replay,
 * because its flush reports success even when the export failed, so the external exporters are registered directly
 * and batched here instead. Replay does not go through this class: it exports to the exporters directly, so it still
 * sees their real result.
 *
 * Queued logs are exported:
 * - as soon as [maxBatchSize] are queued;
 * - [scheduleDelayMs] after the first log of a batch was queued;
 * - when [requestFlush] is called (the app goes to the background, where the process may be killed);
 * - at once, on the calling thread and together with everything queued before them, for logs that [isUrgent] accepts
 *   (crashes captured while the process is dying, which can't wait for the next batch).
 *
 * Like a batching processor, an export failure is not retried: live export is best effort.
 */
internal class BatchingLogRecordExporter(
    private val delegates: List<LogRecordExporter>,
    private val isUrgent: (ReadableLogRecord) -> Boolean = { false },
    private val maxBatchSize: Int = DEFAULT_MAX_BATCH_SIZE,
    private val scheduleDelayMs: Long = DEFAULT_SCHEDULE_DELAY_MS,
    private val scheduler: (delayMs: Long, action: () -> Unit) -> Unit = defaultScheduler(),
) : LogRecordExporter {

    private val lock = Any()
    private var queue = mutableListOf<ReadableLogRecord>()
    private var drainScheduled = false

    override suspend fun export(telemetry: List<ReadableLogRecord>): OperationResultCode {
        if (telemetry.isEmpty()) {
            return OperationResultCode.Success
        }
        val exportNow = synchronized(lock) {
            queue.addAll(telemetry)
            val full = queue.size >= maxBatchSize || telemetry.any(isUrgent)
            if (!full && !drainScheduled) {
                drainScheduled = true
                scheduler(scheduleDelayMs) { runBlocking { drain() } }
            }
            full
        }
        return if (exportNow) drain() else OperationResultCode.Success
    }

    /** Exports everything queued soon, without blocking the caller. */
    fun requestFlush() {
        scheduler(0L) { runBlocking { drain() } }
    }

    override suspend fun forceFlush(): OperationResultCode {
        val exported = drain()
        val flushed = delegates.map { runCatching { it.forceFlush() }.getOrDefault(OperationResultCode.Failure) }
        return combine(flushed + exported)
    }

    override suspend fun shutdown(): OperationResultCode {
        drain()
        return combine(delegates.map { runCatching { it.shutdown() }.getOrDefault(OperationResultCode.Failure) })
    }

    /** Takes everything queued and exports it as one batch per exporter. */
    private suspend fun drain(): OperationResultCode {
        val batch = synchronized(lock) {
            drainScheduled = false
            if (queue.isEmpty()) {
                return OperationResultCode.Success
            }
            queue.also { queue = mutableListOf() }.toList()
        }
        return combine(delegates.map { runCatching { it.export(batch) }.getOrDefault(OperationResultCode.Failure) })
    }

    private fun combine(results: List<OperationResultCode>): OperationResultCode = when {
        results.all { it == OperationResultCode.Success } -> OperationResultCode.Success
        else -> OperationResultCode.Failure
    }

    internal companion object {
        const val DEFAULT_MAX_BATCH_SIZE = 50
        const val DEFAULT_SCHEDULE_DELAY_MS = 5_000L

        private fun defaultScheduler(): (Long, () -> Unit) -> Unit {
            val executor: ScheduledExecutorService by lazy {
                Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "emb-otel-log-batch").apply { isDaemon = true }
                }
            }
            return { delayMs, action -> executor.schedule(action, delayMs, TimeUnit.MILLISECONDS) }
        }
    }
}
