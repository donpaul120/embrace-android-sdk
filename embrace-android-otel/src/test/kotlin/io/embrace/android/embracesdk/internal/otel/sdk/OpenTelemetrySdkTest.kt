package io.embrace.android.embracesdk.internal.otel.sdk

import io.embrace.android.embracesdk.assertions.assertExpectedAttributes
import io.embrace.android.embracesdk.fakes.FakeClock
import io.embrace.android.embracesdk.fakes.FakeLogRecordExporter
import io.embrace.android.embracesdk.fakes.FakeLogRecordProcessor
import io.embrace.android.embracesdk.fakes.FakeOtelKotlinClock
import io.embrace.android.embracesdk.fakes.FakeSpanExporter
import io.embrace.android.embracesdk.fakes.FakeSpanService
import io.embrace.android.embracesdk.internal.SystemInfo
import io.embrace.android.embracesdk.internal.otel.config.OtelSdkConfig
import io.embrace.android.embracesdk.internal.otel.logs.EventServiceImpl
import io.embrace.android.embracesdk.internal.otel.logs.LogSink
import io.embrace.android.embracesdk.internal.otel.logs.LogSinkImpl
import io.embrace.android.embracesdk.internal.otel.spans.SpanSink
import io.embrace.android.embracesdk.internal.otel.spans.SpanSinkImpl
import io.embrace.android.embracesdk.internal.utils.Provider
import io.opentelemetry.kotlin.logging.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

internal class OpenTelemetrySdkTest {

    private lateinit var spanSink: SpanSink
    private lateinit var logSink: LogSink
    private lateinit var systemInfo: SystemInfo
    private lateinit var configuration: OtelSdkConfig
    private lateinit var spanExporter: FakeSpanExporter
    private lateinit var logExporter: FakeLogRecordExporter
    private lateinit var sdk: OtelSdkWrapper

    @Before
    fun setup() {
        spanSink = SpanSinkImpl()
        logSink = LogSinkImpl()
        systemInfo = SystemInfo()
        sdk = createSdkWrapper { sdk.sdkLogger }
    }

    @Test
    fun `check resource added by sdk tracer`() {
        sdk.sdkTracer.startSpan("test").end()
        spanExporter.exportedSpans.single().resource.assertExpectedAttributes(
            expectedServiceName = configuration.packageName,
            expectedServiceVersion = configuration.appVersion,
            systemInfo = systemInfo,
            expectedDistroName = configuration.sdkName,
            expectedDistroVersion = configuration.sdkVersion
        )
    }

    @Test
    fun `replay logger exports to external exporters but not to the embrace log sink`() {
        checkNotNull(sdk.externalReplayLogger).logger.emit(body = "replayed")
        assertEquals("replayed", logExporter.exportedLogs.single().body?.toString())
        assertEquals(0, logSink.logsForNextBatch().size)
    }

    @Test
    fun `replay logger is null when no external log export is configured`() {
        val wrapper = OtelSdkWrapper(
            otelClock = FakeOtelKotlinClock(FakeClock()),
            configuration = OtelSdkConfig(
                spanSink = spanSink,
                logSink = logSink,
                sdkName = "sdk",
                sdkVersion = "1.0",
                appVersion = "2.5.1",
                packageName = "com.test.app",
                systemInfo = systemInfo,
            ),
            spanService = FakeSpanService(),
            eventService = EventServiceImpl { sdk.sdkLogger },
            useKotlinSdk = false,
        )
        assertNull(wrapper.externalReplayLogger)
    }

    @Test
    fun `crash logs are exported live by default`() {
        sdk.sdkLogger.emit(body = "crash", attributes = { setStringAttribute("emb.type", "sys.android.crash") })

        assertEquals("crash", logExporter.exportedLogs.single().body?.toString())
    }

    @Test
    fun `crash logs are not exported live when live crash export is disabled but are still stored`() {
        configuration.disableLiveCrashExport()

        sdk.sdkLogger.emit(body = "crash", attributes = { setStringAttribute("emb.type", "sys.android.crash") })
        sdk.sdkLogger.emit(body = "rn crash", attributes = { setStringAttribute("emb.type", "sys.android.react_native_crash") })
        sdk.sdkLogger.emit(body = "log", attributes = { setStringAttribute("emb.type", "sys.log") })
        configuration.flushLiveLogExportNow()

        assertEquals(listOf("log"), logExporter.exportedLogs.map { it.body?.toString() })
        assertEquals(3, logSink.logsForNextBatch().size)
    }

    @Test
    fun `crash logs skip external processors in the live pipeline but not the replay logger`() {
        val processor = FakeLogRecordProcessor()
        configuration.addLogRecordProcessor(processor)
        configuration.disableLiveCrashExport()

        sdk.sdkLogger.emit(body = "crash", attributes = { setStringAttribute("emb.type", "sys.android.crash") })
        assertTrue(processor.processedLogBodies.isEmpty())

        checkNotNull(sdk.externalReplayLogger).logger.emit(
            body = "replayed crash",
            attributes = { setStringAttribute("emb.type", "sys.android.crash") },
        )
        assertEquals(listOf("replayed crash"), processor.processedLogBodies)
        assertEquals("replayed crash", logExporter.exportedLogs.single().body?.toString())
    }

    @Test
    fun `check resource added by sdk logger`() {
        sdk.sdkLogger.emit()
        configuration.flushLiveLogExportNow()
        checkNotNull(logExporter.exportedLogs).single().resource.assertExpectedAttributes(
            expectedServiceName = configuration.packageName,
            expectedServiceVersion = configuration.appVersion,
            systemInfo = systemInfo,
            expectedDistroName = configuration.sdkName,
            expectedDistroVersion = configuration.sdkVersion
        )
    }

    @Test
    fun `sdk name and version used as instrumentation scope for tracer instance used by embrace`() {
        sdk.sdkTracer
            .startSpan("test")
            .end()
        with(spanExporter.exportedSpans.single().instrumentationScopeInfo) {
            assertEquals(configuration.sdkName, name)
            assertEquals(configuration.sdkVersion, version)
            assertNull(schemaUrl)
        }
    }

    @Test
    fun `instrumentation scope set properly on external tracer`() {
        val tracer = sdk.openTelemetryKotlin.tracerProvider.getTracer(
            name = "testScope",
            version = "v1",
            schemaUrl = "url"
        )
        tracer.startSpan("test").end()
        with(spanExporter.exportedSpans.single().instrumentationScopeInfo) {
            assertEquals("testScope", name)
            assertEquals("v1", version)
            assertEquals("url", schemaUrl)
        }
    }

    @Test
    fun `sdk name and version used as instrumentation scope for logger instance used by embrace`() {
        sdk.sdkLogger.emit()
        configuration.flushLiveLogExportNow()
        with(logExporter.exportedLogs.single().instrumentationScopeInfo) {
            assertEquals(configuration.sdkName, name)
            assertEquals(configuration.sdkVersion, version)
            assertNull(schemaUrl)
        }
    }

    @Test
    fun `instrumentation scope set properly on external logger`() {
        val loggerProvider = sdk.openTelemetryKotlin.loggerProvider
        val logger = loggerProvider.getLogger(
            name = "testScope",
            version = "v1",
            schemaUrl = "url"
        )
        logger.emit()
        configuration.flushLiveLogExportNow()
        with(logExporter.exportedLogs.single().instrumentationScopeInfo) {
            assertEquals("testScope", name)
            assertEquals("v1", version)
            assertEquals("url", schemaUrl)
        }
    }

    @Test
    fun `verify that the default StorageContext is used if Java SDK is used`() {
        sdk = createSdkWrapper { sdk.sdkLogger }
        assertEquals("default", System.getProperty("io.opentelemetry.context.contextStorageProvider"))
    }

    private fun createOtelSdkConfig(): OtelSdkConfig {
        val configuration = OtelSdkConfig(
            spanSink = spanSink,
            logSink = logSink,
            sdkName = "sdk",
            sdkVersion = "1.0",
            appVersion = "2.5.1",
            packageName = "com.test.app",
            systemInfo = systemInfo,
        )
        spanExporter = FakeSpanExporter()
        logExporter = FakeLogRecordExporter()
        configuration.addSpanExporter(spanExporter)
        configuration.addLogExporter(logExporter)

        return configuration
    }

    private fun createSdkWrapper(sdkLoggerSupplier: Provider<Logger>): OtelSdkWrapper {
        configuration = createOtelSdkConfig()
        return OtelSdkWrapper(
            otelClock = FakeOtelKotlinClock(FakeClock()),
            configuration = configuration,
            spanService = FakeSpanService(),
            eventService = EventServiceImpl(sdkLoggerSupplier),
            useKotlinSdk = false,
        )
    }
}
