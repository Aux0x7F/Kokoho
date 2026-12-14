package org.tucsoncommunity.kokoho.runtime

import android.content.Context
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.tucsoncommunity.kokoho.capture.ScanBudgetTier
import org.tucsoncommunity.kokoho.capture.SensorHealthSupervisor
import org.tucsoncommunity.kokoho.capture.TravelMode
import org.tucsoncommunity.kokoho.online.PoliceAircraft
import org.tucsoncommunity.kokoho.posture.DeviceTrustManager
import org.tucsoncommunity.kokoho.posture.EvaluatedThreat
import org.tucsoncommunity.kokoho.posture.KokohoAlertDriver
import org.tucsoncommunity.kokoho.posture.KokohoHubClient
import org.tucsoncommunity.kokoho.posture.KokohoPostureEngine
import org.tucsoncommunity.kokoho.posture.KokohoSignatures
import org.tucsoncommunity.kokoho.posture.PostureColor
import org.tucsoncommunity.kokoho.posture.PostureSnapshot
import org.tucsoncommunity.kokoho.service.ScanForegroundService
import org.tucsoncommunity.kokoho.ui.StatusWidget
import org.tucsoncommunity.kokoho.usb.UsbSensorSupervisor
import java.util.Locale

/**
 * Single service-backed reactive runtime for Kokoho Android (Constitute-style plumbing).
 *
 * Owns one structured [CoroutineScope] (`SupervisorJob() + Dispatchers.Default`), the single
 * `/v1/stream` Hub SSE lifecycle, and all hot [StateFlow] / [SharedFlow] slices consumed by
 * `MainActivity`, `MapFragment`, `DeviceDetailActivity`, `StatusWidget`, and `KokohoAlertDriver`.
 *
 * Views collect immutable state slices push-first and never poll posture or duplicate SSE streams.
 */
object KokohoRuntime {

    val EMPTY_POSTURE_SNAPSHOT: PostureSnapshot = PostureSnapshot(
        color = PostureColor.GREEN,
        headline = "No threats detected",
        subheadline = "",
        distanceAndBearingText = "",
        bottomConfidenceText = "",
        primaryThreat = null,
        activeThreats = emptyList(),
        monitorGroups = emptyList(),
        mapThreats = emptyList(),
        enabledScopeText = "All",
        evaluatedAtMs = 0L
    )

    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var serviceAttached: Boolean = false

    @Volatile
    private var runtimeJob: CompletableJob = SupervisorJob()

    @Volatile
    private var collectorDispatcher: CoroutineDispatcher = Dispatchers.Default

    @Volatile
    private var runtimeScope: CoroutineScope = CoroutineScope(runtimeJob + Dispatchers.Default)

    private var widgetCollectorJob: Job? = null

    private var latestHubFlights: List<KokohoHubClient.RemoteFlightTrack> = emptyList()
    private var latestLocalFlights: List<KokohoHubClient.RemoteFlightTrack> = emptyList()

    private val _postureFlow = MutableStateFlow(EMPTY_POSTURE_SNAPSHOT)
    val postureFlow: StateFlow<PostureSnapshot> = _postureFlow.asStateFlow()

    private val _entitiesFlow = MutableStateFlow<List<EvaluatedThreat>>(emptyList())
    val entitiesFlow: StateFlow<List<EvaluatedThreat>> = _entitiesFlow.asStateFlow()

    private val _flightsFlow = MutableStateFlow<List<KokohoHubClient.RemoteFlightTrack>>(emptyList())
    val flightsFlow: StateFlow<List<KokohoHubClient.RemoteFlightTrack>> = _flightsFlow.asStateFlow()

    private val _panicsFlow = MutableStateFlow<List<KokohoHubClient.RemotePanicAlert>>(emptyList())
    val panicsFlow: StateFlow<List<KokohoHubClient.RemotePanicAlert>> = _panicsFlow.asStateFlow()

    private val _sensorHealthFlow = MutableStateFlow(SensorHealthSupervisor.snapshot())
    val sensorHealthFlow: StateFlow<SensorHealthSupervisor.HealthSnapshot> = _sensorHealthFlow.asStateFlow()

    private val _shareStateFlow = MutableStateFlow(ShareState())
    val shareStateFlow: StateFlow<ShareState> = _shareStateFlow.asStateFlow()

    private val _travelModeFlow = MutableStateFlow(TravelMode.STOPPED)
    val travelModeFlow: StateFlow<TravelMode> = _travelModeFlow.asStateFlow()

    private val _scanBudgetTierFlow = MutableStateFlow(ScanBudgetTier.FULL)
    val scanBudgetTierFlow: StateFlow<ScanBudgetTier> = _scanBudgetTierFlow.asStateFlow()

    private val _eventsFlow = MutableSharedFlow<KokohoRuntimeEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val eventsFlow: SharedFlow<KokohoRuntimeEvent> = _eventsFlow.asSharedFlow()

    /** Exposes the active structured runtime scope for service-owned background work. */
    val scope: CoroutineScope
        get() = runtimeScope

    /**
     * Safe lazy process-scoped initialization if an Activity opens before [ScanForegroundService]
     * starts. Wires SensorHealthSupervisor, UsbSensorSupervisor, DeviceTrustManager, and cached
     * state without duplicating the Hub SSE stream.
     */
    fun ensureInitialized(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            appContext = app
            if (initialized) return
            initialized = true
            wireSupervisorsLocked(app)
            hydrateInitialStateLocked(app)
            ensureWidgetCollectorLocked(app)
        }
    }

    /**
     * Binds [KokohoRuntime] to the lifecycle of [ScanForegroundService].
     */
    fun attachToService(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            appContext = app
            serviceAttached = true
            if (!initialized) {
                initialized = true
                wireSupervisorsLocked(app)
                hydrateInitialStateLocked(app)
            }
            ensureWidgetCollectorLocked(app)
        }
        refreshShareState(app, scanningOverride = ScanForegroundService.isRunning)
    }

    /**
     * Called when [ScanForegroundService] transitions into active scanning.
     * Owns starting the single live `/v1/stream` Hub SSE connection.
     */
    fun onScanningStarted(context: Context) {
        val app = context.applicationContext ?: context
        attachToService(app)
        refreshShareState(app, scanningOverride = true)
        ensureStreamRunning(app)
        KokohoPostureEngine.requestEvaluationAsync(app, urgent = false)
    }

    /**
     * Called from [ScanForegroundService.onDestroy] to tear down service-owned transport cleanly
     * and transition observers (including [StatusWidget]) into the paused state.
     */
    fun detachFromService(context: Context) {
        val app = context.applicationContext ?: context
        stopStream(app)
        synchronized(lock) {
            serviceAttached = false
        }
        _travelModeFlow.value = TravelMode.STOPPED
        _scanBudgetTierFlow.value = ScanBudgetTier.FULL
        refreshShareState(app, sseStatusOverride = "stopped", scanningOverride = false)
        runCatching { StatusWidget.updateAll(app, force = false) }
    }

    /**
     * Single owner for starting the live `/v1/stream` Hub SSE connection.
     * Activities never call [KokohoHubClient.start] directly.
     */
    fun ensureStreamRunning(context: Context) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (!KokohoSignatures.isAuxnetEnabled(app)) {
            KokohoHubClient.stop(app)
            refreshShareState(app, sseStatusOverride = "offline-first")
            return
        }
        KokohoHubClient.start(app)
        refreshShareState(app, sseStatusOverride = KokohoHubClient.statusLabel)
    }

    /**
     * Single owner for stopping the live `/v1/stream` Hub SSE connection.
     */
    fun stopStream(context: Context) {
        val app = context.applicationContext ?: context
        KokohoHubClient.stop(app)
        refreshShareState(app, sseStatusOverride = KokohoHubClient.statusLabel)
    }

    /**
     * Derived deduplicated [Flow] for a single entity UUID (consumed by `DeviceDetailActivity`).
     */
    fun entityFlow(uuid: String): Flow<EvaluatedThreat?> {
        val target = KokohoSignatures.normalizeEntityId(uuid)
        return entitiesFlow
            .map { list ->
                list.firstOrNull {
                    KokohoSignatures.normalizeEntityId(it.uuid).equals(target, ignoreCase = true)
                }
            }
            .distinctUntilChanged()
    }

    /** Looks up the latest evaluated entity by UUID from [entitiesFlow]. */
    fun findEntity(uuid: String): EvaluatedThreat? {
        val target = KokohoSignatures.normalizeEntityId(uuid)
        return _entitiesFlow.value.firstOrNull {
            KokohoSignatures.normalizeEntityId(it.uuid).equals(target, ignoreCase = true)
        }
    }

    /**
     * Pure deduplicated [Flow] driving [StatusWidget] updates from [postureFlow],
     * [sensorHealthFlow], and [shareStateFlow].
     */
    fun widgetStateFlow(): Flow<WidgetRenderState> = combine(
        postureFlow,
        sensorHealthFlow,
        shareStateFlow
    ) { posture, health, share ->
        buildWidgetRenderState(posture, health, share)
    }.distinctUntilChanged()

    internal fun buildWidgetRenderState(
        posture: PostureSnapshot,
        health: SensorHealthSupervisor.HealthSnapshot,
        share: ShareState
    ): WidgetRenderState {
        val primary = posture.primaryThreat ?: posture.activeThreats.firstOrNull()
        return WidgetRenderState(
            isRunning = share.scanningRunning,
            color = posture.color,
            headline = posture.headline,
            activeThreatCount = posture.activeThreats.size,
            primaryThreatUuid = primary?.uuid,
            primaryThreatLabel = primary?.friendlyLabel?.ifBlank { primary.agency.friendlyLabel },
            primaryThreatProximityM = primary?.effectiveProximityM,
            usbState = share.usbState,
            wifiThrottled = health.isWifiThrottled
        )
    }

    // ---- Push Publishers ----

    /**
     * Publishes an evaluated [PostureSnapshot] into [postureFlow] and [entitiesFlow],
     * and dispatches live alerts immediately via [KokohoAlertDriver] when scanning is active.
     */
    fun publishPosture(
        snapshot: PostureSnapshot,
        context: Context? = null,
        dispatchAlerts: Boolean = true
    ) {
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) {
            ensureInitialized(ctx)
        }
        _postureFlow.value = snapshot
        _entitiesFlow.value = mergeEvaluatedEntities(snapshot)

        if (dispatchAlerts && ctx != null && ScanForegroundService.isRunning) {
            val action = KokohoAlertDriver.onPostureEvaluated(ctx, snapshot, snapshot.evaluatedAtMs)
            if (action.shouldAlert) {
                _eventsFlow.tryEmit(KokohoRuntimeEvent.ThreatAlertTriggered(action))
            }
        }
    }

    /**
     * Publishes Hub flight tracks and merges them with any live local ADS-B aircraft into [flightsFlow].
     */
    fun publishHubFlights(
        hubTracks: List<KokohoHubClient.RemoteFlightTrack>,
        context: Context? = null
    ) {
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) ensureInitialized(ctx)
        val merged = synchronized(lock) {
            latestHubFlights = hubTracks
            mergeFlightsLocked()
        }
        _flightsFlow.value = merged
    }

    /**
     * Publishes local ADS-B aircraft (RTL-SDR / online fallback) and merges with Hub flights into [flightsFlow].
     */
    fun publishLocalAircraft(
        seen: List<PoliceAircraft.Seen>,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val ctx = appContext
        val localTracks = seen.mapNotNull { entry ->
            val p = entry.plane
            if (!p.lat.isFinite() || !p.lon.isFinite()) return@mapNotNull null
            val phaseAssessment = PoliceAircraft.evaluateFlightPhase(p)
            if (phaseAssessment.shouldDiscardGrounded) return@mapNotNull null
            val hexUpper = p.hex.trim().removePrefix("~").uppercase(Locale.US)
            if (hexUpper.isBlank()) return@mapNotNull null
            val label = p.registration?.takeIf { it.isNotBlank() }
                ?: p.callsign?.takeIf { it.isNotBlank() }
                ?: p.owner?.takeIf { it.isNotBlank() }
                ?: hexUpper
            val isPmc = org.tucsoncommunity.kokoho.posture.KokohoAviationRules.isPmc(
                owner = p.owner,
                registration = p.registration,
                callsign = p.callsign,
                type = p.type,
                hex = hexUpper,
                label = label
            )
            if (ctx != null && (p.military || isPmc)) {
                if (!KokohoSignatures.isMilitaryAircraftVisible(
                        context = ctx,
                        label = "$label ${p.owner.orEmpty()}".trim(),
                        facets = listOf("adsb:icao:$hexUpper"),
                        owner = p.owner,
                        exactAgency = if (isPmc) "DOD_PMC" else "MILITARY"
                    )
                ) {
                    return@mapNotNull null
                }
            }
            val entityUuid = KokohoPostureEngine.deterministicUuidV5("adsb:icao:$hexUpper")
            val altM = p.altitudeFt?.let { it * 0.3048 }
            val point = if (altM != null) {
                listOf(p.lat, p.lon, nowMs.toDouble(), altM)
            } else {
                listOf(p.lat, p.lon, nowMs.toDouble())
            }
            KokohoHubClient.RemoteFlightTrack(
                trackUuid = "local:$hexUpper",
                entityUuid = entityUuid,
                category = if (p.military) "MILITARY" else "DHS_AMO",
                label = label,
                startedAtMs = nowMs,
                endedAtMs = nowMs,
                avgVelocityMps = (p.speedKt ?: 0.0) * 0.514444,
                simplifiedPolyline = listOf(point),
                headingDeg = p.trackDeg,
                speedMps = p.speedKt?.let { it * 0.514444 },
                flightPhase = phaseAssessment.phase,
                altAglFt = phaseAssessment.altAglFt,
                behaviorSummary = phaseAssessment.behaviorSummaryEn
            )
        }
        val merged = synchronized(lock) {
            latestLocalFlights = localTracks
            mergeFlightsLocked()
        }
        _flightsFlow.value = merged
    }

    /**
     * Replaces the current active panic list (e.g. from `/v1/state` or `/v1/panic/active`).
     */
    fun publishPanics(
        panics: List<KokohoHubClient.RemotePanicAlert>,
        context: Context? = null
    ) {
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) ensureInitialized(ctx)
        val prevIds = _panicsFlow.value.associateBy { it.panicId }
        _panicsFlow.value = panics
        for (panic in panics) {
            val prev = prevIds[panic.panicId]
            if (prev == null || prev.updatedAtMs < panic.updatedAtMs || prev.status != panic.status) {
                if (panic.status.equals("ACTIVE", ignoreCase = true) ||
                    panic.status.equals("FALSE_ALARM", ignoreCase = true)
                ) {
                    _eventsFlow.tryEmit(KokohoRuntimeEvent.PanicAlertReceived(panic))
                    if (ctx != null) {
                        KokohoAlertDriver.onPanicAlertReceived(ctx, panic)
                    }
                }
            }
        }
    }

    /**
     * Publishes a single live SSE or mutation panic alert update immediately into [panicsFlow],
     * [eventsFlow], and [KokohoAlertDriver].
     */
    fun publishPanicUpdate(
        panic: KokohoHubClient.RemotePanicAlert,
        context: Context? = null
    ) {
        if (panic.panicId.isBlank()) return
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) ensureInitialized(ctx)
        val current = _panicsFlow.value
        val next = if (panic.status.equals("ALL_CLEAR", ignoreCase = true) ||
            panic.status.equals("CLEARED", ignoreCase = true) ||
            panic.status.equals("EXPIRED", ignoreCase = true)
        ) {
            current.filterNot { it.panicId == panic.panicId }
        } else {
            current.filterNot { it.panicId == panic.panicId } + panic
        }
        _panicsFlow.value = next
        _eventsFlow.tryEmit(KokohoRuntimeEvent.PanicAlertReceived(panic))
        if (ctx != null) {
            KokohoAlertDriver.onPanicAlertReceived(ctx, panic)
        }
    }

    /**
     * Called when an SSE threat object arrives on `/v1/stream`. Triggers immediate posture evaluation
     * so views reflect remote updates with zero polling delay.
     */
    fun publishSseThreatObject(
        @Suppress("UNUSED_PARAMETER") obj: KokohoHubClient.RemoteThreatObject,
        context: Context? = null
    ) {
        val ctx = context?.applicationContext ?: context ?: appContext ?: return
        if (ScanForegroundService.isRunning) {
            KokohoPostureEngine.requestEvaluationAsync(ctx, urgent = true)
        }
    }

    /** Publishes a live [SensorHealthSupervisor.HealthSnapshot] into [sensorHealthFlow]. */
    fun publishSensorHealth(snapshot: SensorHealthSupervisor.HealthSnapshot) {
        _sensorHealthFlow.value = snapshot
    }

    /** Publishes the current hysteretic [TravelMode] into [travelModeFlow]. */
    fun publishTravelMode(mode: TravelMode) {
        if (_travelModeFlow.value != mode) {
            _travelModeFlow.value = mode
        }
    }

    /** Publishes the active [ScanBudgetTier] into [scanBudgetTierFlow]. */
    fun publishScanBudgetTier(tier: ScanBudgetTier) {
        if (_scanBudgetTierFlow.value != tier) {
            _scanBudgetTierFlow.value = tier
        }
    }

    /** Publishes a live [UsbSensorSupervisor.State] transition into [shareStateFlow]. */
    fun publishUsbState(state: UsbSensorSupervisor.State) {
        if (_shareStateFlow.value.usbState != state) {
            _shareStateFlow.value = _shareStateFlow.value.copy(usbState = state)
        }
    }

    /** Emits a one-shot [KokohoRuntimeEvent.UsbDisconnected] event and refreshes [shareStateFlow]. */
    fun publishUsbDisconnected(
        deviceName: String,
        reason: String,
        unexpectedDrop: Boolean,
        context: Context? = null
    ) {
        _eventsFlow.tryEmit(
            KokohoRuntimeEvent.UsbDisconnected(
                deviceName = deviceName,
                reason = reason,
                unexpectedDrop = unexpectedDrop
            )
        )
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) {
            refreshShareState(ctx)
        }
    }

    /** Emits a [KokohoRuntimeEvent.SyncCompleted] event and refreshes posture/share state. */
    fun publishSyncCompleted(
        source: String,
        seq: Long = KokohoHubClient.lastSeq,
        completedAtMs: Long = System.currentTimeMillis(),
        context: Context? = null
    ) {
        _eventsFlow.tryEmit(KokohoRuntimeEvent.SyncCompleted(source, seq, completedAtMs))
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) {
            refreshShareState(ctx, sseStatusOverride = KokohoHubClient.statusLabel)
            if (ScanForegroundService.isRunning) {
                KokohoPostureEngine.requestEvaluationAsync(ctx, urgent = false)
            }
        }
    }

    /** Recomputes and publishes immutable [ShareState] into [shareStateFlow]. */
    fun refreshShareState(
        context: Context,
        sseStatusOverride: String? = null,
        scanningOverride: Boolean? = null
    ) {
        val app = context.applicationContext ?: context
        val auxnet = KokohoSignatures.isAuxnetEnabled(app)
        val contribAllowed = KokohoSignatures.isContributionAllowedInSettings(app)
        val sharing = KokohoSignatures.isSharingActive(app)
        val enrolled = DeviceTrustManager.isEnrolled(app)
        val role = if (enrolled) DeviceTrustManager.enrolledRole(app) else ""
        val sseStatus = sseStatusOverride ?: KokohoHubClient.statusLabel
        val sseConnected = sseStatus.startsWith("connected", ignoreCase = true) ||
            sseStatus.startsWith("live", ignoreCase = true)
        val running = scanningOverride ?: ScanForegroundService.isRunning
        val usbState = UsbSensorSupervisor.currentState()

        _shareStateFlow.value = ShareState(
            auxnetEnabled = auxnet,
            contributionAllowed = contribAllowed,
            sharingActive = sharing,
            enrolled = enrolled,
            seatRole = role,
            sseStatus = sseStatus,
            sseConnected = sseConnected,
            scanningRunning = running,
            usbState = usbState
        )
    }

    /** Updates scanning state explicitly in [shareStateFlow] (useful for service & tests). */
    fun setScanningRunning(running: Boolean, context: Context? = null) {
        val ctx = context?.applicationContext ?: context ?: appContext
        if (ctx != null) {
            refreshShareState(ctx, scanningOverride = running)
        } else {
            _shareStateFlow.value = _shareStateFlow.value.copy(scanningRunning = running)
        }
    }

    /**
     * Allows unit/Robolectric tests to bind runtime collectors on a deterministic dispatcher
     * (such as [Dispatchers.Unconfined]) without sleeps or races.
     */
    internal fun bindCollectorsForTest(
        context: Context,
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
    ) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            appContext = app
            collectorDispatcher = dispatcher
            widgetCollectorJob?.cancel()
            widgetCollectorJob = null
            if (!initialized) {
                initialized = true
                wireSupervisorsLocked(app)
                hydrateInitialStateLocked(app)
            }
            ensureWidgetCollectorLocked(app)
        }
    }

    /** Clears posture and entity state (invoked when local posture state is reset). */
    fun clearPostureState() {
        _postureFlow.value = EMPTY_POSTURE_SNAPSHOT
        _entitiesFlow.value = emptyList()
    }

    /**
     * Cleanly cancels all child jobs, recreates the structured [CoroutineScope],
     * and resets all flows to clean initial values for hermetic unit tests.
     */
    fun resetForTest() {
        synchronized(lock) {
            widgetCollectorJob?.cancel()
            widgetCollectorJob = null
            runtimeJob.cancel()
            runtimeJob = SupervisorJob()
            collectorDispatcher = Dispatchers.Default
            runtimeScope = CoroutineScope(runtimeJob + Dispatchers.Default)

            latestHubFlights = emptyList()
            latestLocalFlights = emptyList()
            appContext = null
            initialized = false
            serviceAttached = false
        }

        _postureFlow.value = EMPTY_POSTURE_SNAPSHOT
        _entitiesFlow.value = emptyList()
        _flightsFlow.value = emptyList()
        _panicsFlow.value = emptyList()
        _sensorHealthFlow.value = SensorHealthSupervisor.snapshot()
        _shareStateFlow.value = ShareState()
        _travelModeFlow.value = TravelMode.STOPPED
        _scanBudgetTierFlow.value = ScanBudgetTier.FULL
    }

    // ---- Internal Helpers ----

    private fun wireSupervisorsLocked(@Suppress("UNUSED_PARAMETER") app: Context) {
        // SensorHealthSupervisor, UsbSensorSupervisor, and DeviceTrustManager push directly into
        // KokohoRuntime without holding Activity/View listener registrations (zero leak-gate noise).
    }

    private fun hydrateInitialStateLocked(app: Context) {
        _sensorHealthFlow.value = SensorHealthSupervisor.snapshot()
        KokohoPostureEngine.peekLatestSnapshot()?.let { snap ->
            _postureFlow.value = snap
            _entitiesFlow.value = mergeEvaluatedEntities(snap)
        }
        latestHubFlights = KokohoHubClient.cachedFlightTracks()
        _flightsFlow.value = mergeFlightsLocked()
        _panicsFlow.value = KokohoHubClient.cachedActivePanics()
        refreshShareState(app)
    }

    private fun ensureWidgetCollectorLocked(app: Context) {
        if (widgetCollectorJob?.isActive == true) return
        widgetCollectorJob = runtimeScope.launch(collectorDispatcher) {
            widgetStateFlow().collect { state ->
                runCatching {
                    StatusWidget.onRuntimeWidgetState(app, state, _postureFlow.value)
                }
            }
        }
    }

    private fun mergeEvaluatedEntities(snapshot: PostureSnapshot): List<EvaluatedThreat> {
        if (snapshot.activeThreats.isEmpty() && snapshot.mapThreats.isEmpty()) return emptyList()
        val byUuid = LinkedHashMap<String, EvaluatedThreat>(
            snapshot.activeThreats.size + snapshot.mapThreats.size
        )
        for (threat in snapshot.activeThreats) {
            byUuid[KokohoSignatures.normalizeEntityId(threat.uuid).lowercase(Locale.US)] = threat
        }
        for (threat in snapshot.mapThreats) {
            val key = KokohoSignatures.normalizeEntityId(threat.uuid).lowercase(Locale.US)
            byUuid.putIfAbsent(key, threat)
        }
        return byUuid.values.toList()
    }

    private fun mergeFlightsLocked(): List<KokohoHubClient.RemoteFlightTrack> {
        if (latestHubFlights.isEmpty() && latestLocalFlights.isEmpty()) return emptyList()
        val byKey = LinkedHashMap<String, KokohoHubClient.RemoteFlightTrack>(
            latestHubFlights.size + latestLocalFlights.size
        )
        for (track in latestHubFlights) {
            val k = track.entityUuid.ifBlank { track.trackUuid }.lowercase(Locale.US)
            if (k.isNotBlank()) byKey[k] = track
        }
        for (track in latestLocalFlights) {
            val k = track.entityUuid.ifBlank { track.trackUuid }.lowercase(Locale.US)
            if (k.isNotBlank()) byKey.putIfAbsent(k, track)
        }
        return byKey.values.toList()
    }
}
