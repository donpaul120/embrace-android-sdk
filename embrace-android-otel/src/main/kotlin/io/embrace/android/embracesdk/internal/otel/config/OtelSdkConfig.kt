package io.embrace.android.embracesdk.internal.otel.config

import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.otel.logs.BatchingLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordExporter
import io.embrace.android.embracesdk.internal.otel.logs.DefaultLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LiveExportFilteringLogRecordProcessor
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.isProcessTerminatingCrash
import io.embrace.android.embracesdk.internal.otel.sdk.IdGenerator
import io.embrace.android.embracesdk.internal.otel.spans.DefaultSpanExporter
import io.embrace.android.embracesdk.internal.otel.spans.EmbraceSpanProcessor
import io.embrace.android.embracesdk.internal.otel.spans.SpanSink
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.opentelemetry.kotlin.attributes.AttributesMutator
import io.opentelemetry.kotlin.logging.export.LogRecordExporter
import io.opentelemetry.kotlin.logging.export.LogRecordProcessor
import io.opentelemetry.kotlin.logging.model.ReadableLogRecord
import io.opentelemetry.kotlin.semconv.AndroidAttributes
import io.opentelemetry.kotlin.semconv.DeviceAttributes
import io.opentelemetry.kotlin.semconv.OsAttributes
import io.opentelemetry.kotlin.semconv.ServiceAttributes
import io.opentelemetry.kotlin.semconv.TelemetryAttributes
import io.opentelemetry.kotlin.tracing.export.SpanExporter
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap

class OtelSdkConfig(
    spanSink: SpanSink,
    logSink: LogSink,
    val sdkName: String,
    val sdkVersion: String,
    val appVersion: String,
    val packageName: String,
    private val systemInfo: SystemInfo,
    private val sessionIdProvider: () -> String? = { null },
    private val processIdentifierProvider: () -> String = IdGenerator.Companion::generateLaunchInstanceId,
) {

    private val customAttributes: MutableMap<String, String> = ConcurrentHashMap()

    /**
     * Supplies the current user identifier for the `user.id` span attribute. Set during SDK init, once the
     * user service exists; read on every span start.
     */
    @Volatile
    var userIdProvider: () -> String? = { null }

    val resourceAction: AttributesMutator.() -> Unit
        get() = {
            setStringAttribute(ServiceAttributes.SERVICE_NAME, packageName)
            setStringAttribute(ServiceAttributes.SERVICE_VERSION, appVersion)
            setStringAttribute(OsAttributes.OS_NAME, systemInfo.osName)
            setStringAttribute(OsAttributes.OS_VERSION, systemInfo.osVersion)
            setStringAttribute(OsAttributes.OS_TYPE, systemInfo.osType)
            setStringAttribute(OsAttributes.OS_BUILD_ID, systemInfo.osBuild)
            setStringAttribute(AndroidAttributes.ANDROID_OS_API_LEVEL, systemInfo.androidOsApiLevel)
            setStringAttribute(DeviceAttributes.DEVICE_MANUFACTURER, systemInfo.deviceManufacturer)
            setStringAttribute(DeviceAttributes.DEVICE_MODEL_IDENTIFIER, systemInfo.deviceModel)
            setStringAttribute(DeviceAttributes.DEVICE_MODEL_NAME, systemInfo.deviceModel)
            setStringAttribute(TelemetryAttributes.TELEMETRY_DISTRO_NAME, sdkName)
            setStringAttribute(TelemetryAttributes.TELEMETRY_DISTRO_VERSION, sdkVersion)

            customAttributes.forEach {
                setStringAttribute(it.key, it.value)
            }
        }

    /**
     * Unique ID generated for an instance of the app process and not related to the actual process ID assigned by the OS.
     * This allows us to explicitly relate all the sessions associated with a particular app launch rather than having the backend figure
     * this out by proximity for stitched sessions.
     */
    val processIdentifier: String by lazy {
        EmbTrace.trace("process-identifier-init", processIdentifierProvider)
    }

    private val externalSpanExporters = mutableListOf<SpanExporter>()
    private val externalSpanProcessors = mutableListOf<SpanProcessor>()
    private val externalLogExporters = mutableListOf<LogRecordExporter>()
    private val externalLogRecordProcessors = mutableListOf<LogRecordProcessor>()

    private var exportEnabled: Boolean = true
    private val exportCheck: () -> Boolean = { exportEnabled }

    fun disableDataExport() {
        exportEnabled = false
    }

    @Volatile
    private var liveCrashExportEnabled: Boolean = true

    /**
     * Whether a log should be exported live to the external exporters and processors. Crash logs are held back when
     * live crash export is disabled.
     */
    private val liveExportFilter: (ReadableLogRecord) -> Boolean = {
        liveCrashExportEnabled || !it.isProcessTerminatingCrash()
    }

    /**
     * Stops JVM and React Native crash logs from being exported live to the external exporters and processors. They
     * are still persisted and are delivered once, by replaying them on the next launch.
     *
     * Used in OTel-only mode: a crash exported live from the dying process often still reaches the backend, and the
     * replay then delivers it a second time.
     */
    fun disableLiveCrashExport() {
        liveCrashExportEnabled = false
    }

    private val spanExporter: SpanExporter by lazy {
        DefaultSpanExporter(
            spanSink = spanSink,
            externalExporters = externalSpanExporters.toList(),
            exportCheck = exportCheck,
        )
    }
    val spanProcessor: SpanProcessor by lazy {
        EmbraceSpanProcessor(
            sessionIdProvider,
            processIdentifier,
            spanExporter,
            userIdProvider = { userIdProvider() },
        )
    }

    /**
     * The external log exporters for live export, batched so each log is not its own export request. Null when no
     * external log exporter is registered. Replay uses the exporters directly, not this.
     */
    private val liveLogExportBatcher: BatchingLogRecordExporter? by lazy {
        externalLogExporters.toList().takeIf { it.isNotEmpty() }?.let { exporters ->
            BatchingLogRecordExporter(
                delegates = exporters,
                isUrgent = { it.isProcessTerminatingCrash() },
            )
        }
    }

    /** Exports the live logs batched for external exporters soon, e.g. when the app goes to the background. */
    fun flushLiveLogExport() {
        liveLogExportBatcher?.requestFlush()
    }

    /** Exports the batched live logs now and waits for the result: for tests, which check exports right away. */
    fun flushLiveLogExportNow() {
        runBlocking { liveLogExportBatcher?.forceFlush() }
    }

    private val logRecordExporter: LogRecordExporter by lazy {
        DefaultLogRecordExporter(
            logSink = logSink,
            externalExporters = listOfNotNull(liveLogExportBatcher),
            exportCheck = exportCheck,
            externalExportFilter = liveExportFilter,
        )
    }

    val logRecordProcessor: LogRecordProcessor by lazy {
        DefaultLogRecordProcessor(logRecordExporter)
    }

    fun addSpanExporter(spanExporter: SpanExporter) {
        externalSpanExporters.add(spanExporter)
    }

    fun addSpanProcessor(spanProcessor: SpanProcessor) {
        externalSpanProcessors.add(spanProcessor)
    }

    fun getExternalSpanProcessors(): List<SpanProcessor> = externalSpanProcessors.toList()

    fun getExternalSpanExporters(): List<SpanExporter> = externalSpanExporters.toList()

    fun addLogExporter(logExporter: LogRecordExporter) {
        externalLogExporters.add(logExporter)
    }

    fun addLogRecordProcessor(logRecordProcessor: LogRecordProcessor) {
        externalLogRecordProcessors.add(logRecordProcessor)
    }

    fun getExternalLogRecordProcessors(): List<LogRecordProcessor> = externalLogRecordProcessors.toList()

    /**
     * The external log processors for the live pipeline, which skip logs that must not be exported live.
     */
    fun getLiveExternalLogRecordProcessors(): List<LogRecordProcessor> =
        externalLogRecordProcessors.map { LiveExportFilteringLogRecordProcessor(it, liveExportFilter) }

    fun getExternalLogExporters(): List<LogRecordExporter> = externalLogExporters.toList()

    fun hasConfiguredOtlpExport(): Boolean = externalLogExporters.isNotEmpty() || externalLogRecordProcessors.isNotEmpty() ||
        externalSpanExporters.isNotEmpty() || externalSpanProcessors.isNotEmpty()

    fun setResourceAttribute(key: String, value: String) {
        customAttributes[key] = value
    }
}
