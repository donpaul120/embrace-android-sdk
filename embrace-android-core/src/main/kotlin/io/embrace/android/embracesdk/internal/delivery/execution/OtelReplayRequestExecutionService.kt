package io.embrace.android.embracesdk.internal.delivery.execution

import io.embrace.android.embracesdk.internal.arch.schema.EmbType
import io.embrace.android.embracesdk.internal.arch.schema.PrivateSpan
import io.embrace.android.embracesdk.internal.clock.Clock
import io.embrace.android.embracesdk.internal.delivery.SupportedEnvelopeType
import io.embrace.android.embracesdk.internal.logging.InternalErrorType
import io.embrace.android.embracesdk.internal.logging.InternalLogger
import io.embrace.android.embracesdk.internal.otel.ReplayExport
import io.embrace.android.embracesdk.internal.otel.sdk.ExternalReplayLogger
import io.embrace.android.embracesdk.internal.otel.sdk.ExternalReplayTracer
import io.embrace.android.embracesdk.internal.otel.sdk.findAttributeValue
import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.Log
import io.embrace.android.embracesdk.internal.payload.LogPayload
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.payload.Span
import io.embrace.android.embracesdk.internal.serialization.PlatformSerializer
import io.embrace.android.embracesdk.internal.session.getSessionId
import io.embrace.android.embracesdk.internal.store.KeyValueStore
import io.embrace.android.embracesdk.semconv.EmbSessionAttributes
import io.opentelemetry.kotlin.logging.Logger
import io.opentelemetry.kotlin.logging.SeverityNumber
import io.opentelemetry.kotlin.semconv.LogAttributes
import io.opentelemetry.kotlin.semconv.SessionAttributes
import io.opentelemetry.kotlin.tracing.SpanKind
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream

/**
 * A [RequestExecutionService] for when the SDK only exports via OpenTelemetry (no app ID).
 *
 * Instead of sending payloads to the Embrace backend, it replays persisted telemetry that never reached the
 * externally registered OTel processors and exporters because the process died first:
 *
 * - crash logs from CRASH envelopes, through [replayLoggerProvider];
 * - thread blockages (ANRs) from SESSION envelopes, through [replayTracerProvider]. These exist when a session was
 *   cached to disk and its process was killed (e.g. an ANR dialog's "Close app", or a swipe from recents) before
 *   the session could end and export them live.
 *
 * Everything else is reported as delivered without being replayed: in OTel-only mode it was already exported live,
 * so replaying it would duplicate it.
 *
 * A payload is only reported as delivered once the replay pipeline has been flushed and every exporter succeeded.
 * Otherwise it is kept and retried, so a crash is not lost when the device is offline on the next launch.
 *
 * Retries are bounded, so a collector that keeps rejecting telemetry does not cause endless retries:
 *
 * - after [maxAttempts] failed exports the payload is given up (deleted), counting attempts across launches in
 *   [store] because the scheduler's own retry count starts again at zero on every launch;
 * - telemetry older than [maxAgeMs] (by the time it was recorded) is given up without being exported.
 *
 * Giving up is reported as an internal error. Disk use is also bounded by payload storage (at most 500 files, and
 * files older than 7 days are pruned).
 *
 * Crashes may be delivered twice. External exporters are called synchronously on the crashing thread, so a fast,
 * synchronous exporter can deliver the crash live before the process dies, and it is replayed again here. Replayed
 * telemetry carries [REPLAYED_ATTRIBUTE] so backends can deduplicate on `log.record.uid`. A retry after a partial
 * failure also re-sends to exporters that already succeeded.
 *
 * A JVM crash ends its session live, which exports the session's thread blockages before the process dies. The
 * session's last periodic cache can still be resurrected as a second SESSION envelope whose blockages lack the
 * sequence id, so blockages from sessions that ended in a replayed JVM crash are not replayed. This relies on CRASH
 * envelopes being delivered before SESSION envelopes, which the delivery priority order guarantees.
 *
 * That dedupe only holds within one app launch: the set of sessions that ended in a JVM crash is kept in memory. If the
 * crash is delivered in one launch and the session's cached envelope only in a later one (e.g. the process dies in
 * between, or the crash is given up), that session's blockages can be replayed even though they were exported live.
 * Within one payload, a blockage present in both the spans and the span snapshots is replayed once (by span ID).
 */
class OtelReplayRequestExecutionService(
    private val replayLoggerProvider: () -> ExternalReplayLogger?,
    private val serializer: PlatformSerializer,
    private val logger: InternalLogger,
    private val clock: Clock,
    private val store: KeyValueStore? = null,
    private val replayTracerProvider: () -> ExternalReplayTracer? = { null },
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
) : RequestExecutionService {

    private val attempts = ReplayAttempts(store)

    /** Sessions that ended in a JVM crash, whose thread blockages were exported live when the session ended. */
    private val sessionsEndedByJvmCrash: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun attemptHttpRequest(
        payloadStream: () -> InputStream,
        envelopeType: SupportedEnvelopeType,
        payloadType: String,
    ): ExecutionResult {
        return when (envelopeType) {
            SupportedEnvelopeType.CRASH -> replayCrashes(payloadStream)
            SupportedEnvelopeType.SESSION -> replayThreadBlockages(payloadStream)
            else -> ExecutionResult.Success
        }
    }

    private fun replayCrashes(payloadStream: () -> InputStream): ExecutionResult {
        val replayLogger = replayLoggerProvider() ?: return ExecutionResult.Success
        return readAndReplay(flush = replayLogger::flush) {
            val envelope: Envelope<LogPayload> = GZIPInputStream(payloadStream()).use {
                serializer.fromJson(it, Envelope.logEnvelopeType)
            }
            val logs = envelope.data.logs?.filter(::isReplayable).orEmpty()
            logs.mapNotNullTo(sessionsEndedByJvmCrash) { it.attributes?.findAttributeValue(SESSION_ID_ATTRIBUTE) }
            if (logs.isEmpty()) {
                return@readAndReplay null
            }
            ReplayBatch(
                id = "crash:" + logs.joinToString(",") {
                    it.attributes?.findAttributeValue(LogAttributes.LOG_RECORD_UID) ?: it.timeUnixNano.toString()
                },
                recordedAtNanos = logs.mapNotNull { it.timeUnixNano }.minOrNull(),
                replay = { logs.forEach { replay(replayLogger.logger, it) } },
            )
        }
    }

    private fun replayThreadBlockages(payloadStream: () -> InputStream): ExecutionResult {
        val replayTracer = replayTracerProvider() ?: return ExecutionResult.Success
        return readAndReplay(flush = replayTracer::flush) {
            val envelope: Envelope<SessionPartPayload> = GZIPInputStream(payloadStream()).use {
                serializer.fromJson(it, Envelope.sessionEnvelopeType)
            }
            val sessionId = envelope.getSessionId()
            if (sessionId != null && sessionId in sessionsEndedByJvmCrash) {
                return@readAndReplay null
            }
            val blockages = ((envelope.data.spans ?: emptyList()) + (envelope.data.spanSnapshots ?: emptyList()))
                .filter(::isUnexportedThreadBlockage)
                .distinctBy { it.spanId }
            if (blockages.isEmpty()) {
                return@readAndReplay null
            }
            ReplayBatch(
                id = "blockage:" + blockages.joinToString(",") { it.spanId ?: it.startTimeNanos.toString() },
                recordedAtNanos = blockages.mapNotNull { it.startTimeNanos }.minOrNull(),
                replay = { blockages.forEach { replay(replayTracer, it, sessionId) } },
            )
        }
    }

    /**
     * Telemetry read from one payload that still needs exporting.
     *
     * @param id identifies the telemetry across launches (crash log UIDs or blockage span IDs), to count attempts.
     * @param recordedAtNanos when the oldest of it was recorded, for the age limit.
     */
    private class ReplayBatch(val id: String, val recordedAtNanos: Long?, val replay: () -> Unit)

    /**
     * Reads the payload with [read] (null when there is nothing to replay), replays it, then flushes the pipeline.
     * An unreadable payload is not retried because it will not become readable; a failed export is, because the
     * exporter may recover, until the attempt or age limit is reached.
     *
     * Replay and flush run inside [ReplayExport.run], so Java-backed exporters wait for and report their real result.
     */
    private fun readAndReplay(flush: () -> Boolean, read: () -> ReplayBatch?): ExecutionResult = ReplayExport.run {
        val batch = try {
            read() ?: return@run ExecutionResult.Success
        } catch (exc: Throwable) {
            logger.trackInternalError(InternalErrorType.PayloadDeliveryFail, exc)
            return@run ExecutionResult.Incomplete(exc, retry = false)
        }
        val ageMs = batch.recordedAtNanos?.let { clock.now() - it / NANOS_PER_MILLI }
        if (ageMs != null && ageMs > maxAgeMs) {
            return@run giveUp(batch, "older than $maxAgeMs ms")
        }
        if (attempts.get(batch.id) >= maxAttempts) {
            return@run giveUp(batch, "already failed $maxAttempts times")
        }
        try {
            batch.replay()
        } catch (exc: Throwable) {
            logger.trackInternalError(InternalErrorType.PayloadDeliveryFail, exc)
            attempts.forget(batch.id)
            return@run ExecutionResult.Incomplete(exc, retry = false)
        }
        if (flush()) {
            attempts.forget(batch.id)
            return@run ExecutionResult.Success
        }
        val failed = attempts.increment(batch.id)
        if (failed >= maxAttempts) {
            giveUp(batch, "failed $failed times")
        } else {
            ExecutionResult.Incomplete(IllegalStateException("Replay to external OTel exporters failed"), retry = true)
        }
    }

    /** Stops retrying: the scheduler deletes a payload whose result must not be retried. */
    private fun giveUp(batch: ReplayBatch, reason: String): ExecutionResult {
        attempts.forget(batch.id)
        val exc = IllegalStateException("Gave up replaying ${batch.id.substringBefore(':')} to OTel exporters: $reason")
        logger.trackInternalError(InternalErrorType.PayloadDeliveryFail, exc)
        return ExecutionResult.Incomplete(exc, retry = false)
    }

    /**
     * Failed replay attempts per [ReplayBatch.id], kept in [store] so they add up across launches. Without a store
     * they are counted for this process only. At most [MAX_TRACKED_BATCHES] entries are kept.
     */
    private class ReplayAttempts(private val store: KeyValueStore?) {
        private val inMemory = mutableMapOf<String, String>()

        @Synchronized
        fun get(id: String): Int = read()[id]?.toIntOrNull() ?: 0

        @Synchronized
        fun increment(id: String): Int {
            val counts = read().toMutableMap()
            val count = (counts[id]?.toIntOrNull() ?: 0) + 1
            counts.remove(id)
            while (counts.size >= MAX_TRACKED_BATCHES) {
                counts.remove(counts.keys.first())
            }
            counts[id] = count.toString()
            write(counts)
            return count
        }

        @Synchronized
        fun forget(id: String) {
            val counts = read()
            if (id in counts) {
                write(counts - id)
            }
        }

        private fun read(): Map<String, String> = store?.getStringMap(ATTEMPTS_KEY) ?: inMemory

        private fun write(counts: Map<String, String>) {
            if (store != null) {
                store.edit { putStringMap(ATTEMPTS_KEY, counts) }
            } else {
                inMemory.clear()
                inMemory.putAll(counts)
            }
        }
    }

    private fun isReplayable(log: Log): Boolean {
        val attrs = log.attributes ?: return false
        if (attrs.findAttributeValue(PrivateSpan.key) != null) {
            return false
        }
        return attrs.findAttributeValue(EMB_TYPE) in crashTypes
    }

    /**
     * Thread blockages recorded when a session ends go through the OTel span pipeline, which exports them live and
     * stamps [SEQUENCE_ID_ATTRIBUTE] on them. Blockages taken from a cached session snapshot never went through the
     * pipeline, so they lack that attribute: those are the only ones that still need exporting.
     */
    private fun isUnexportedThreadBlockage(span: Span): Boolean {
        val attrs = span.attributes ?: return false
        return attrs.findAttributeValue(EMB_TYPE) == EmbType.Performance.ThreadBlockage.value &&
            attrs.findAttributeValue(SEQUENCE_ID_ATTRIBUTE) == null &&
            attrs.findAttributeValue(PrivateSpan.key) == null &&
            span.name != null &&
            span.startTimeNanos != null
    }

    private fun replay(replayLogger: Logger, log: Log) {
        replayLogger.emit(
            body = log.body,
            timestamp = log.timeUnixNano,
            // Stored as the enum ordinal by LogMapper (not the OTel severity number), so read it back the same way.
            severityNumber = log.severityNumber?.let { SeverityNumber.entries.getOrNull(it) },
            severityText = log.severityText,
            attributes = {
                log.attributes?.forEach { attr ->
                    val key = attr.key
                    val value = attr.data
                    if (key != null && value != null) {
                        setStringAttribute(key, value)
                    }
                }
                setStringAttribute(REPLAYED_ATTRIBUTE, "true")
            },
        )
    }

    private fun replay(replayTracer: ExternalReplayTracer, span: Span, sessionId: String?) {
        val startTimeNanos = checkNotNull(span.startTimeNanos)
        val otelSpan = replayTracer.tracer.startSpan(
            name = checkNotNull(span.name),
            parentContext = replayTracer.rootContext,
            spanKind = SpanKind.INTERNAL,
            startTimestamp = startTimeNanos,
        )
        span.attributes?.forEach { attr ->
            val key = attr.key
            val value = attr.data
            if (key != null && value != null) {
                otelSpan.setStringAttribute(key, value)
            }
        }
        if (sessionId != null && span.attributes?.findAttributeValue(SESSION_ID_ATTRIBUTE) == null) {
            otelSpan.setStringAttribute(SESSION_ID_ATTRIBUTE, sessionId)
        }
        otelSpan.setStringAttribute(REPLAYED_ATTRIBUTE, "true")
        span.events?.forEach { event ->
            val name = event.name ?: return@forEach
            otelSpan.addEvent(name, event.timestampNanos) {
                event.attributes?.forEach { attr ->
                    val key = attr.key
                    val value = attr.data
                    if (key != null && value != null) {
                        setStringAttribute(key, value)
                    }
                }
            }
        }
        otelSpan.end(span.endTimeNanos ?: startTimeNanos)
    }

    private companion object {
        /** Failed exports after which a payload is given up, counted across launches. */
        const val DEFAULT_MAX_ATTEMPTS = 10

        /** Age after which telemetry is given up without being exported: the same as payload storage keeps files. */
        const val DEFAULT_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1_000L

        const val NANOS_PER_MILLI = 1_000_000L
        const val ATTEMPTS_KEY = "io.embrace.otel.replay.failed_attempts"
        const val MAX_TRACKED_BATCHES = 50
        const val EMB_TYPE = "emb.type"
        const val SESSION_ID_ATTRIBUTE = SessionAttributes.SESSION_ID
        const val SEQUENCE_ID_ATTRIBUTE = EmbSessionAttributes.EMB_PRIVATE_SEQUENCE_ID

        /** Marks telemetry that was persisted by a previous process and exported on a later launch. */
        const val REPLAYED_ATTRIBUTE = "emb.delivery.replayed"

        /**
         * Crashes captured while the process is dying, when live export may not complete. Native crashes are not
         * included: they are emitted on the next launch while the process is healthy, so live export delivers them.
         */
        val crashTypes = setOf(
            EmbType.System.Crash.value,
            EmbType.System.ReactNativeCrash.value,
        )
    }
}
