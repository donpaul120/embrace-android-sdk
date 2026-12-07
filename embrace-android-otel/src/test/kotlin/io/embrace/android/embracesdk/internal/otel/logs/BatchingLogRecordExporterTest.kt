package io.embrace.android.embracesdk.internal.otel.logs

import io.embrace.android.embracesdk.fakes.FakeReadWriteLogRecord
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class BatchingLogRecordExporterTest {

    /** Records each export call as one batch. */
    private class RecordingExporter(var result: OperationResultCode = OperationResultCode.Success) : LogRecordExporter {
        val batches = mutableListOf<List<ReadableLogRecord>>()
        var flushCount = 0
        var shutdownCount = 0

        override suspend fun export(telemetry: List<ReadableLogRecord>): OperationResultCode {
            batches += telemetry
            return result
        }

        override suspend fun forceFlush(): OperationResultCode {
            flushCount++
            return OperationResultCode.Success
        }

        override suspend fun shutdown(): OperationResultCode {
            shutdownCount++
            return OperationResultCode.Success
        }
    }

    private lateinit var exporter: RecordingExporter
    private lateinit var batcher: BatchingLogRecordExporter
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()

    @Before
    fun setUp() {
        exporter = RecordingExporter()
        batcher = BatchingLogRecordExporter(
            delegates = listOf(exporter),
            isUrgent = { it.body == "crash" },
            maxBatchSize = 3,
            scheduleDelayMs = 5_000L,
            scheduler = { delayMs, action -> scheduled += delayMs to action },
        )
    }

    private fun log(body: String) = FakeReadWriteLogRecord(body = body)

    private fun export(vararg bodies: String) = runBlocking { batcher.export(bodies.map(::log)) }

    private fun runScheduled() {
        val actions = scheduled.toList()
        scheduled.clear()
        actions.forEach { it.second() }
    }

    private fun exportedBodies() = exporter.batches.map { batch -> batch.map { it.body } }

    @Test
    fun `logs are queued and exported together after the delay`() {
        export("a")
        export("b")

        assertTrue(exporter.batches.isEmpty())
        assertEquals(listOf(5_000L), scheduled.map { it.first })

        runScheduled()
        assertEquals(listOf(listOf("a", "b")), exportedBodies())
    }

    @Test
    fun `a full batch is exported at once`() {
        export("a", "b")
        export("c")

        assertEquals(listOf(listOf("a", "b", "c")), exportedBodies())
    }

    @Test
    fun `an urgent log is exported at once with everything queued before it`() {
        export("a")
        export("crash")

        assertEquals(listOf(listOf("a", "crash")), exportedBodies())
    }

    @Test
    fun `the scheduled export after an early export sends nothing twice`() {
        export("a")
        export("crash")
        runScheduled()

        assertEquals(1, exporter.batches.size)
    }

    @Test
    fun `a new batch schedules a new export`() {
        export("a")
        runScheduled()
        export("b")

        assertEquals(1, scheduled.size)
        runScheduled()
        assertEquals(listOf(listOf("a"), listOf("b")), exportedBodies())
    }

    @Test
    fun `requested flush exports the queue without waiting for the delay`() {
        export("a")
        batcher.requestFlush()

        assertEquals(listOf(5_000L, 0L), scheduled.map { it.first })
        scheduled.removeAt(0)
        runScheduled()
        assertEquals(listOf(listOf("a")), exportedBodies())
    }

    @Test
    fun `force flush exports the queue and flushes every exporter`() {
        export("a")

        assertEquals(OperationResultCode.Success, runBlocking { batcher.forceFlush() })
        assertEquals(listOf(listOf("a")), exportedBodies())
        assertEquals(1, exporter.flushCount)
    }

    @Test
    fun `shutdown exports the queue and shuts down every exporter`() {
        export("a")

        runBlocking { batcher.shutdown() }
        assertEquals(listOf(listOf("a")), exportedBodies())
        assertEquals(1, exporter.shutdownCount)
    }

    @Test
    fun `every exporter gets the same batch and one failing does not stop the others`() {
        val failing = object : LogRecordExporter {
            override suspend fun export(telemetry: List<ReadableLogRecord>): OperationResultCode = error("boom")
            override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success
            override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
        }
        val second = RecordingExporter()
        batcher = BatchingLogRecordExporter(
            delegates = listOf(failing, exporter, second),
            maxBatchSize = 1,
            scheduler = { _, _ -> },
        )

        assertEquals(OperationResultCode.Failure, export("a"))
        assertEquals(listOf(listOf("a")), exportedBodies())
        assertEquals(1, second.batches.size)
    }

    @Test
    fun `nothing is exported for an empty export or an empty queue`() {
        export()
        runBlocking { batcher.forceFlush() }

        assertTrue(exporter.batches.isEmpty())
        assertTrue(scheduled.isEmpty())
    }
}
