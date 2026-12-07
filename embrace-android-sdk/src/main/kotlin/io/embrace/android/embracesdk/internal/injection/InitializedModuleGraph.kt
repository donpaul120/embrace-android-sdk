package io.embrace.android.embracesdk.internal.injection

import android.content.Context
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.delivery.execution.OtelReplayRequestExecutionService
import io.embrace.android.embracesdk.internal.delivery.execution.RequestExecutionService
import io.embrace.android.embracesdk.internal.instrumentation.startup.DataCaptureServiceModule
import io.embrace.android.embracesdk.internal.instrumentation.startup.DataCaptureServiceModuleSupplier
import io.embrace.android.embracesdk.internal.instrumentation.thread.blockage.ThreadBlockageService
import io.embrace.android.embracesdk.internal.instrumentation.thread.blockage.ThreadBlockageServiceSupplier
import io.embrace.android.embracesdk.internal.storage.StorageService
import io.embrace.android.embracesdk.internal.utils.BuildVersionChecker
import io.embrace.android.embracesdk.internal.utils.EmbTrace
import io.embrace.android.embracesdk.internal.utils.Provider
import io.embrace.android.embracesdk.internal.utils.VersionChecker

/**
 * Constructed module dependencies that will be used by the initialized SDK.
 */
@Suppress("UseCheckOrError")
internal class InitializedModuleGraph(
    context: Context,
    versionChecker: VersionChecker = BuildVersionChecker,
    override val initModule: InitModule,
    override val openTelemetryModule: OpenTelemetryModule,
    private val coreModuleSupplier: CoreModuleSupplier,
    private val configServiceSupplier: ConfigServiceSupplier,
    private val workerThreadModuleSupplier: WorkerThreadModuleSupplier,
    private val storageServiceSupplier: StorageServiceSupplier,
    private val essentialServiceModuleSupplier: EssentialServiceModuleSupplier,
    private val featureModuleSupplier: FeatureModuleSupplier,
    private val instrumentationModuleSupplier: InstrumentationModuleSupplier,
    private val dataCaptureServiceModuleSupplier: DataCaptureServiceModuleSupplier,
    private val deliveryModuleSupplier: DeliveryModuleSupplier,
    private val threadBlockageServiceSupplier: ThreadBlockageServiceSupplier,
    private val logModuleSupplier: LogModuleSupplier,
    private val userSessionOrchestrationModuleSupplier: UserSessionOrchestrationModuleSupplier,
    private val payloadSourceModuleSupplier: PayloadSourceModuleSupplier,
) : ModuleGraph {

    override val coreModule: CoreModule = init {
        coreModuleSupplier(context, initModule)
    }

    override val workerThreadModule: WorkerThreadModule = init {
        workerThreadModuleSupplier()
    }.apply {
        EmbTrace.trace("span-service-init") {
            openTelemetryModule.spanService.initializeService(coreModule.sdkStartTime)
        }
        EmbTrace.trace("event-service-init") {
            openTelemetryModule.eventService.initializeService(coreModule.sdkStartTime)
        }
    }

    override val configService: ConfigService = init {
        configServiceSupplier(
            initModule,
            coreModule,
            openTelemetryModule,
            workerThreadModule,
        )
    }.apply {
        EmbTrace.trace("sdk-disable-check") {
            EmbTrace.trace("behavior-check") {
                if (sdkModeBehavior.isSdkDisabled()) {
                    // bail out early. Caught at a higher-level that relies on this specific type
                    throw SdkDisabledException()
                }
            }
        }
    }

    override val essentialServiceModule: EssentialServiceModule = init {
        essentialServiceModuleSupplier(
            initModule,
            configService,
            openTelemetryModule,
            coreModule,
            workerThreadModule,
            { null },
            { null },
        )
    }

    override val storageService: StorageService = init {
        storageServiceSupplier(initModule, coreModule, workerThreadModule)
    }

    override val instrumentationModule: InstrumentationModule = init {
        instrumentationModuleSupplier(
            initModule,
            openTelemetryModule,
            workerThreadModule,
            configService,
            essentialServiceModule,
            coreModule,
            storageService,
        )
    }

    override val featureModule: FeatureModule = init {
        featureModuleSupplier(
            instrumentationModule,
            configService,
            storageService,
        )
    }

    override val dataCaptureServiceModule: DataCaptureServiceModule = init {
        dataCaptureServiceModuleSupplier(
            initModule.clock,
            initModule.logger,
            instrumentationModule.instrumentationArgs.destination,
            configService,
            versionChecker,
        )
    }

    override val deliveryModule: DeliveryModule? = init {
        val otelOnly = configService.isOnlyUsingOtelExporters()
        if (otelOnly && !openTelemetryModule.otelSdkConfig.hasConfiguredOtlpExport()) {
            null
        } else {
            // Without an app ID, keep the full delivery pipeline (persistence, crash handling, resurrection) but
            // deliver persisted crashes and thread blockages to the configured OTel exporters instead of the Embrace backend.
            val requestExecutionServiceProvider: Provider<RequestExecutionService>? = when {
                otelOnly -> {
                    // Crashes are delivered by the replay, so exporting them live as well would duplicate them.
                    openTelemetryModule.otelSdkConfig.disableLiveCrashExport()
                    val replayServiceProvider: Provider<RequestExecutionService> = {
                        OtelReplayRequestExecutionService(
                            replayLoggerProvider = { openTelemetryModule.otelSdkWrapper.externalReplayLogger },
                            serializer = initModule.jsonSerializer,
                            logger = initModule.logger,
                            clock = initModule.clock,
                            store = coreModule.store,
                            replayTracerProvider = { openTelemetryModule.otelSdkWrapper.externalReplayTracer },
                        )
                    }
                    replayServiceProvider
                }
                else -> null
            }
            deliveryModuleSupplier(
                configService,
                initModule,
                openTelemetryModule,
                workerThreadModule,
                coreModule,
                essentialServiceModule,
                null,
                null,
                requestExecutionServiceProvider,
                null
            )
        }
    }

    override val threadBlockageService: ThreadBlockageService? = init {
        threadBlockageServiceSupplier(instrumentationModule.instrumentationArgs)
    }

    override val payloadSourceModule: PayloadSourceModule = init {
        payloadSourceModuleSupplier(
            initModule,
            coreModule,
            workerThreadModule,
            essentialServiceModule,
            configService,
            openTelemetryModule,
            threadBlockageService,
            deliveryModule
        )
    }

    override val logModule: LogModule = init {
        logModuleSupplier(
            initModule,
            openTelemetryModule,
            essentialServiceModule,
            configService,
            deliveryModule,
            workerThreadModule,
            payloadSourceModule,
        )
    }

    override val userSessionOrchestrationModule: UserSessionOrchestrationModule = init {
        userSessionOrchestrationModuleSupplier(
            initModule,
            openTelemetryModule,
            coreModule,
            essentialServiceModule,
            configService,
            deliveryModule,
            instrumentationModule,
            payloadSourceModule,
            dataCaptureServiceModule.startupService::getSdkStartupDuration,
            logModule,
            workerThreadModule,
        )
    }

    private inline fun <reified T> init(supplier: () -> T): T {
        val module = T::class
        val name = module.simpleName?.removeSuffix("Module")?.lowercase() ?: "module"
        return EmbTrace.trace("$name-init") { supplier() }
    }
}
