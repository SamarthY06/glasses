package dev.openvalet.glasses.ui

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.openvalet.glasses.AppGraph
import dev.openvalet.glasses.BuildConfig
import dev.openvalet.glasses.audio.AudioDiagnostics
import dev.openvalet.glasses.core.GlassesStatus
import dev.openvalet.glasses.core.LinkStatus
import dev.openvalet.glasses.core.Phase
import dev.openvalet.glasses.core.SessionEvent
import dev.openvalet.glasses.core.SessionState
import dev.openvalet.glasses.core.TimelineSnapshot
import dev.openvalet.glasses.glasses.GlassesDiagnostics
import dev.openvalet.glasses.glasses.GlassesPermission
import dev.openvalet.glasses.glasses.GlassesPermissionState
import dev.openvalet.glasses.glasses.RegistrationStatus
import dev.openvalet.glasses.net.PairingInfo
import dev.openvalet.glasses.net.TestResult
import dev.openvalet.glasses.net.testAdapter
import dev.openvalet.glasses.service.BatteryOptimization
import dev.openvalet.glasses.service.Permissions
import dev.openvalet.glasses.service.StartResult
import dev.openvalet.glasses.settings.AdapterEndpoint
import dev.openvalet.glasses.settings.GlassesSettings
import dev.openvalet.glasses.settings.PairingUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Screen { Onboarding, Home, Pair, Settings, Diagnostics }

/** Device checks that are not flows (re-read on resume and after permission results). */
data class Checks(
    val missingPermissions: List<String> = emptyList(),
    val batteryExempt: Boolean = false,
    val samsungBatteryAvailable: Boolean = false,
    val glassesCamera: GlassesPermissionState = GlassesPermissionState.UNKNOWN,
)

data class UiState(
    val session: SessionState = SessionState(),
    val settings: GlassesSettings = GlassesSettings(),
    val link: LinkStatus = LinkStatus.Unpaired,
    val glasses: GlassesStatus = GlassesStatus.NotRegistered,
    val registration: RegistrationStatus = RegistrationStatus.UNAVAILABLE,
    val serviceRunning: Boolean = false,
    val glassesDiagnostics: GlassesDiagnostics? = null,
    val audioDiagnostics: AudioDiagnostics? = null,
    val timelines: List<TimelineSnapshot> = emptyList(),
    val checks: Checks = Checks(),
) {
    val paired: Boolean get() = settings.endpoint != null
}

data class PairUiState(
    val host: String = "",
    val port: String = "7717",
    val token: String = "",
    val name: String? = null,
    /** Set when a PAIR intent arrived: the screen shows a confirmation instead of the form. */
    val confirm: PairingInfo? = null,
    val testing: Boolean = false,
    val message: String? = null,
)

class MainViewModel(private val graph: AppGraph, private val app: Application) : ViewModel() {

    private val _screen = MutableStateFlow(Screen.Home)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    private val _pair = MutableStateFlow(PairUiState())
    val pair: StateFlow<PairUiState> = _pair.asStateFlow()

    private val checks = MutableStateFlow(Checks())
    private var phaseAtDown: Phase = Phase.Off
    private var downAt = 0L

    val ui: StateFlow<UiState> = combine(
        combine(graph.orchestrator.state, graph.settings.settings, graph.adapter.link, ::Triple),
        combine(graph.glasses.link.status, graph.glasses.registration.state, graph.serviceController.isRunning, ::Triple),
        combine(graph.glasses.diagnostics, graph.audio.diagnostics, graph.orchestrator.timelines, ::Triple),
        checks,
    ) { a, b, c, chk ->
        UiState(
            session = a.first,
            settings = a.second,
            link = a.third,
            glasses = b.first,
            registration = b.second,
            serviceRunning = b.third,
            glassesDiagnostics = c.first,
            audioDiagnostics = c.second,
            timelines = c.third,
            checks = chk,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState())

    init {
        refreshChecks()
        viewModelScope.launch {
            val token = graph.tokens.load()
            val needsSetup = token == null || Permissions.missingRuntime(app).isNotEmpty()
            // A PAIR intent may already have opened the Pair screen; do not override it.
            if (needsSetup && _screen.value == Screen.Home) _screen.value = Screen.Onboarding
        }
    }

    fun go(screen: Screen) {
        _screen.value = screen
    }

    // ---------------------------------------------------------------- talking

    fun talkDown() {
        phaseAtDown = graph.orchestrator.state.value.phase
        downAt = graph.clock.elapsedMs()
        TalkGesture.onDown(phaseAtDown)?.let(graph.screenTriggers::emit)
    }

    fun talkUp() {
        val held = graph.clock.elapsedMs() - downAt
        TalkGesture.onUp(phaseAtDown, held)?.let(graph.screenTriggers::emit)
    }

    fun interrupt() = graph.screenTriggers.emit(dev.openvalet.glasses.core.TriggerKind.INTERRUPT)

    fun answer(approved: Boolean) = graph.orchestrator.send(SessionEvent.AnswerTapped(approved))

    fun newConversation() = graph.orchestrator.send(SessionEvent.ResetRequested(hard = false))

    // ---------------------------------------------------------------- session

    /** Returns false when permissions are missing (the UI then shows Onboarding). */
    fun startSession(): Boolean = when (val r = graph.serviceController.start(app)) {
        StartResult.Started -> true
        is StartResult.MissingPermissions -> {
            refreshChecks()
            _screen.value = Screen.Onboarding
            false
        }
    }

    fun stopSession() = graph.serviceController.stop(app)

    fun refreshChecks() {
        viewModelScope.launch {
            val cam = runCatching { graph.glasses.registration.permission(GlassesPermission.CAMERA) }
                .getOrDefault(GlassesPermissionState.UNKNOWN)
            checks.value = Checks(
                missingPermissions = Permissions.missingRuntime(app),
                batteryExempt = BatteryOptimization.isIgnoring(app),
                samsungBatteryAvailable = BatteryOptimization.samsungSleepingAppsIntent(app) != null,
                glassesCamera = cam,
            )
        }
    }

    fun onGlassesPermission(state: GlassesPermissionState) {
        checks.update { it.copy(glassesCamera = state) }
    }

    // ---------------------------------------------------------------- pairing

    fun showPairConfirm(info: PairingInfo) {
        _pair.value = PairUiState(
            host = info.hosts.first(),
            port = info.port.toString(),
            token = info.token,
            name = info.name,
            confirm = info,
        )
        _screen.value = Screen.Pair
    }

    fun editPair(host: String? = null, port: String? = null, token: String? = null) {
        _pair.update {
            it.copy(
                host = host ?: it.host,
                port = port ?: it.port,
                token = token ?: it.token,
                message = null,
            )
        }
    }

    /** Accepts a pasted `glasses://pair?...` URI in the token field as a convenience. */
    fun pastePairingUri(uri: String): Boolean {
        val info = PairingUri.parse(uri) ?: return false
        showPairConfirm(info)
        return true
    }

    fun cancelPairConfirm() {
        _pair.update { it.copy(confirm = null) }
    }

    fun testConnection() {
        val form = _pair.value
        val info = formInfo(form) ?: run {
            _pair.update { it.copy(message = "Enter a host, a port and the 43-character token.") }
            return
        }
        _pair.update { it.copy(testing = true, message = null) }
        viewModelScope.launch {
            val hosts = info.hosts
            var result: TestResult = TestResult.Unreachable
            for (h in hosts) {
                result = testAdapter(
                    graph.http, h, info.port, info.token, graph.settings.deviceId(),
                    "Glasses test", BuildConfig.VERSION_NAME,
                )
                if (result !is TestResult.Unreachable) break
            }
            _pair.update { it.copy(testing = false, message = describe(result)) }
        }
    }

    fun savePairing() {
        val form = _pair.value
        val info = form.confirm ?: formInfo(form) ?: run {
            _pair.update { it.copy(message = "Enter a host, a port and the 43-character token.") }
            return
        }
        viewModelScope.launch {
            graph.tokens.save(info.token)
            graph.settings.update { it.copy(endpoint = AdapterEndpoint(info.hosts, info.port, info.name)) }
            graph.adapter.connectNow()
            _pair.value = PairUiState(message = "Paired with ${info.name ?: info.hosts.first()}.")
            _screen.value = Screen.Home
        }
    }

    fun forgetPairing() {
        viewModelScope.launch {
            graph.tokens.clear()
            graph.settings.update { it.copy(endpoint = null) }
        }
    }

    fun updateSettings(f: (GlassesSettings) -> GlassesSettings) {
        viewModelScope.launch { graph.settings.update(f) }
    }

    private fun formInfo(form: PairUiState): PairingInfo? {
        val hosts = form.host.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val port = form.port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (hosts.isEmpty() || !TOKEN.matches(form.token.trim())) return null
        return PairingInfo(hosts = hosts, port = port, token = form.token.trim(), name = form.name)
    }

    private fun describe(r: TestResult): String = when (r) {
        is TestResult.Ok -> "Connected to Glasses Adapter ${r.adapterVersion}. OpenValet: ${r.backendState}" +
            (r.backendDetail?.let { " ($it)" } ?: "")
        TestResult.Unreachable -> "No answer from the Mac. Check the IP, that the adapter runs, and the Mac firewall."
        TestResult.NotAnAdapter -> "Something answered on that port, but it is not the Glasses Adapter."
        TestResult.TokenRejected -> "The Mac rejected the token. Pair again with the current token."
        TestResult.LockedOut -> "Too many wrong tokens. Wait a minute and try again."
        is TestResult.Failed -> "Connection failed: ${r.message}"
    }

    companion object {
        private val TOKEN = Regex("^[A-Za-z0-9_-]{43}$")

        fun factory(graph: AppGraph, app: Application) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MainViewModel(graph, app) as T
        }
    }
}
