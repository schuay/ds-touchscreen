// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.dstouchscreen

import android.annotation.TargetApi
import android.app.Activity
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import cx.linke.dstouchscreen.ui.InGameDrawerView
import cx.linke.dstouchscreen.ui.LibraryGridView

class MainActivity : Activity(), SurfaceHolder.Callback {

    private enum class CommandKind {
        BOOT,
        SET_PAUSED,
        SAVE_STATE,
        LOAD_STATE,
        STOP,
        QUIT;

        /** May stop the running game, which can take the emulator several seconds. */
        val mayStopGame: Boolean
            get() = this == BOOT || this == STOP || this == QUIT
    }

    private data class PendingCommand(
        val id: Long,
        val kind: CommandKind,
        val bootTitle: String? = null,
        val timeoutRunnable: Runnable,
    )

    private sealed interface UiState {
        data class Picker(val errorMessage: String? = null) : UiState

        data class Connecting(
            val displayName: String,
            val host: HostEndpoint?,
            val discoverForDhcp: Boolean,
        ) : UiState

        data class Streaming(
            val host: HostEndpoint,
            val serverState: ServerControlMessage.State? = null,
            val library: LibrarySnapshot? = null,
            val browsing: Boolean = false,
            val drawerOpen: Boolean = false,
            val pendingCommands: Map<Long, PendingCommand> = emptyMap(),
        ) : UiState

        data class Reconnecting(val host: HostEndpoint) : UiState
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefs: HostPrefs
    private lateinit var discovery: HostDiscovery

    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: AspectRatioSurfaceView
    private lateinit var libraryView: LibraryGridView
    private lateinit var drawerView: InGameDrawerView
    private lateinit var overlayRoot: View
    private lateinit var pickerSection: LinearLayout
    private lateinit var pickerError: TextView
    private lateinit var hostListContainer: LinearLayout
    private lateinit var manualToggleButton: Button
    private lateinit var manualIpSection: LinearLayout
    private lateinit var manualIpInput: EditText
    private lateinit var manualConnectButton: Button
    private lateinit var statusSection: LinearLayout
    private lateinit var statusMessage: TextView
    private lateinit var statusActionButton: Button
    private lateinit var pillContainer: FrameLayout
    private lateinit var resultPill: TextView

    private var uiState: UiState = UiState.Picker()
    private var isStarted: Boolean = false
    private var activeSurface: Surface? = null
    private var activeSession: StreamSession? = null
    private var stoppingSession: StreamSession? = null
    private var resumeHost: HostEndpoint? = null

    private var reconnectDelayMs: Long = INITIAL_RECONNECT_DELAY_MS
    private var dhcpResolveAttempted: Boolean = false
    private var lastBackPressMs: Long = 0L
    private var nextCommandId: Long = 1L

    private var backCallback: Any? = null
    private var backCallbackRegistered: Boolean = false

    private val reconnectRunnable = Runnable { maybeStartSession() }
    private val hidePillRunnable = Runnable { resultPill.visibility = View.GONE }

    private val discoveryListener =
        object : HostDiscovery.Listener {
            override fun onServicesChanged(services: List<NsdServiceInfo>) {
                if (isFinishing || isDestroyed) return
                renderHostList(services)
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (isFinishing || isDestroyed) return
                maybeAutoResolveDhcpIp(service)
            }

            override fun onDiscoveryError(message: String) {
                if (isFinishing || isDestroyed) return
                val current = uiState
                if (current is UiState.Picker) {
                    uiState = UiState.Picker(errorMessage = message)
                    renderUi()
                }
            }
        }

    private val sessionListener =
        object : StreamSession.Listener {
            override fun onConnected(session: StreamSession) {
                if (session !== activeSession || isFinishing || isDestroyed) return
                prefs.saveLastHost(session.endpoint)
                reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                stopDiscovery()
                cancelPendingCommandTimeouts()
                libraryView.reset()
                uiState = UiState.Streaming(host = session.endpoint)
                applyStateChrome()
                renderUi()
            }

            override fun onDisconnected(session: StreamSession, reason: String) {
                if (session !== activeSession || isFinishing || isDestroyed) return
                activeSession = null
                surfaceView.resetTouch()
                cancelPendingCommandTimeouts()
                libraryView.reset()
                hideResultPill()

                when (val current = uiState) {
                    is UiState.Connecting -> {
                        enterPicker(errorMessage = reason)
                    }
                    is UiState.Streaming -> {
                        // The host closes its end while it quits.
                        if (current.pendingCommands.values.any { it.kind == CommandKind.QUIT }) {
                            enterPicker()
                        } else {
                            enterReconnecting(current.host)
                        }
                    }
                    is UiState.Reconnecting -> {
                        scheduleReconnect()
                    }
                    is UiState.Picker -> Unit
                }
            }

            override fun onStateChanged(session: StreamSession, state: ServerControlMessage.State) {
                if (session !== activeSession || isFinishing || isDestroyed) return
                val current = uiState as? UiState.Streaming ?: return
                val nextBrowsing =
                    if (state.state == EmulationState.IDLE) false else current.browsing
                val nextDrawerOpen =
                    if (state.state == EmulationState.IDLE || nextBrowsing) {
                        false
                    } else {
                        current.drawerOpen
                    }
                if (state.state == EmulationState.IDLE || nextBrowsing || nextDrawerOpen) {
                    surfaceView.cancelActiveTouch()
                }
                uiState =
                    current.copy(
                        serverState = state,
                        browsing = nextBrowsing,
                        drawerOpen = nextDrawerOpen,
                    )
                renderUi()
            }

            override fun onLibraryUpdated(session: StreamSession, snapshot: LibrarySnapshot) {
                if (session !== activeSession || isFinishing || isDestroyed) return
                val current = uiState as? UiState.Streaming ?: return
                uiState = current.copy(library = snapshot)
                renderUi()
            }

            override fun onCommandResult(
                session: StreamSession,
                result: ServerControlMessage.Result,
            ) {
                if (session !== activeSession || isFinishing || isDestroyed) return
                resolveCommandResult(result)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION") window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.activity_main)

        prefs = HostPrefs(this)
        discovery = HostDiscovery(this, discoveryListener)

        rootContainer = findViewById(R.id.root_container)
        surfaceView = findViewById(R.id.surface_view)
        libraryView = findViewById(R.id.library_view)
        drawerView = findViewById(R.id.drawer_view)
        overlayRoot = findViewById(R.id.overlay_root)
        pickerSection = findViewById(R.id.picker_section)
        pickerError = findViewById(R.id.picker_error)
        hostListContainer = findViewById(R.id.host_list_container)
        manualToggleButton = findViewById(R.id.manual_toggle_button)
        manualIpSection = findViewById(R.id.manual_ip_section)
        manualIpInput = findViewById(R.id.manual_ip_input)
        manualConnectButton = findViewById(R.id.manual_connect_button)
        statusSection = findViewById(R.id.status_section)
        statusMessage = findViewById(R.id.status_message)
        statusActionButton = findViewById(R.id.status_action_button)
        pillContainer = findViewById(R.id.pill_container)
        resultPill = findViewById(R.id.result_pill)

        setupWindowInsets()
        setupViews()

        val savedHost = prefs.loadLastHost()
        if (savedHost != null) {
            enterConnecting(savedHost, discoverForDhcp = true)
        } else {
            enterPicker()
        }
    }

    override fun onStart() {
        super.onStart()
        isStarted = true
        resumeIfReady()
    }

    override fun onStop() {
        isStarted = false
        pauseForBackground(awaitSurface = false)
        super.onStop()
    }

    override fun onDestroy() {
        discovery.stop()
        cancelPendingCommandTimeouts()
        if (::libraryView.isInitialized) {
            libraryView.reset()
        }
        hideResultPill()
        stopCurrentSession(await = false)
        unregisterBackCallback()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyImmersiveMode()
    }

    @Deprecated("Handled via OnBackInvokedCallback on API 33+")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (uiState is UiState.Picker) {
                super.onBackPressed()
            } else {
                handleBackAction()
            }
        } else {
            super.onBackPressed()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        activeSurface = holder.surface
        resumeIfReady()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        activeSurface = null
        pauseForBackground(awaitSurface = true)
    }

    private fun setupWindowInsets() {
        val density = resources.displayMetrics.density
        val basePillPad = (12f * density).toInt()
        rootContainer.setOnApplyWindowInsetsListener { _, windowInsets ->
            val left: Int
            val top: Int
            val right: Int
            val bottom: Int
            val imeBottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val safe =
                    windowInsets.getInsets(
                        WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars()
                    )
                val ime = windowInsets.getInsets(WindowInsets.Type.ime())
                left = safe.left
                top = safe.top
                right = safe.right
                bottom = safe.bottom
                imeBottom = maxOf(safe.bottom, ime.bottom)
            } else {
                @Suppress("DEPRECATION") val sysLeft = windowInsets.systemWindowInsetLeft
                @Suppress("DEPRECATION") val sysTop = windowInsets.systemWindowInsetTop
                @Suppress("DEPRECATION") val sysRight = windowInsets.systemWindowInsetRight
                @Suppress("DEPRECATION") val sysBottom = windowInsets.systemWindowInsetBottom
                val cutout = windowInsets.displayCutout
                left = maxOf(sysLeft, cutout?.safeInsetLeft ?: 0)
                top = maxOf(sysTop, cutout?.safeInsetTop ?: 0)
                right = maxOf(sysRight, cutout?.safeInsetRight ?: 0)
                bottom = maxOf(sysBottom, cutout?.safeInsetBottom ?: 0)
                imeBottom = bottom
            }

            overlayRoot.setPadding(left, top, right, imeBottom)
            libraryView.setPadding(left, top, right, bottom)
            drawerView.setPadding(left, top, right, bottom)
            pillContainer.setPadding(
                left + basePillPad,
                top + basePillPad,
                right + basePillPad,
                basePillPad,
            )
            windowInsets
        }
    }

    private fun setupViews() {
        surfaceView.holder.addCallback(this)
        surfaceView.onTouchInput = { action, x, y ->
            if (action == Protocol.ACTION_UP || isGameTouchActive()) {
                activeSession?.sendTouch(action, x, y)
            }
        }

        libraryView.onGameSelected = { game -> handleLibraryGameTap(game) }
        libraryView.onReturnToGame = {
            val current = uiState as? UiState.Streaming
            if (current != null && current.browsing) {
                uiState = current.copy(browsing = false)
                renderUi()
            }
        }
        libraryView.onQuitHost = {
            dispatchCommand(CommandKind.QUIT) { id -> ClientCommand.Quit(id = id) }
        }
        libraryView.onSwitchHost = { cancelAndReturnToPicker() }

        drawerView.onDismiss = {
            val current = uiState as? UiState.Streaming
            if (current != null && current.drawerOpen) {
                uiState = current.copy(drawerOpen = false)
                renderUi()
            }
        }
        drawerView.onTogglePause = { wantPaused ->
            dispatchCommand(CommandKind.SET_PAUSED) { id ->
                ClientCommand.SetPaused(id = id, paused = wantPaused)
            }
        }
        drawerView.onSaveState = {
            dispatchCommand(CommandKind.SAVE_STATE) { id -> ClientCommand.SaveState(id = id) }
        }
        drawerView.onLoadState = {
            dispatchCommand(CommandKind.LOAD_STATE) { id -> ClientCommand.LoadState(id = id) }
        }
        drawerView.onSwitchGame = {
            val current = uiState as? UiState.Streaming
            if (current != null) {
                surfaceView.cancelActiveTouch()
                uiState = current.copy(browsing = true, drawerOpen = false)
                renderUi()
            }
        }
        drawerView.onStopGame = {
            dispatchCommand(CommandKind.STOP) { id -> ClientCommand.Stop(id = id) }
        }
        drawerView.onQuitHost = {
            dispatchCommand(CommandKind.QUIT) { id -> ClientCommand.Quit(id = id) }
        }
        drawerView.onSwitchHost = { cancelAndReturnToPicker() }

        val lastManualIp = prefs.loadLastManualIp()
        if (lastManualIp.isNotEmpty()) {
            manualIpInput.setText(lastManualIp)
        }

        manualToggleButton.setOnClickListener {
            val showing = manualIpSection.visibility == View.VISIBLE
            manualIpSection.visibility = if (showing) View.GONE else View.VISIBLE
            if (!showing) {
                manualIpInput.requestFocus()
            }
        }

        manualConnectButton.setOnClickListener { submitManualIp() }

        manualIpInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                submitManualIp()
                true
            } else {
                false
            }
        }

        statusActionButton.setOnClickListener { cancelAndReturnToPicker() }
    }

    private fun isGameTouchActive(): Boolean {
        val current = uiState as? UiState.Streaming ?: return false
        val serverState = current.serverState ?: return true
        return serverState.state != EmulationState.IDLE && !current.browsing && !current.drawerOpen
    }

    private fun handleLibraryGameTap(game: LibraryGame) {
        val current = uiState as? UiState.Streaming ?: return
        val library = current.library ?: return
        val serverState = current.serverState ?: return
        if (current.pendingCommands.values.any { it.kind == CommandKind.BOOT }) return

        val isActiveGame =
            serverState.state != EmulationState.IDLE &&
                serverState.libraryRev == library.rev &&
                serverState.gameId >= 0 &&
                serverState.gameId == game.id
        if (isActiveGame) {
            uiState = current.copy(browsing = false)
            renderUi()
            return
        }

        dispatchCommand(CommandKind.BOOT, bootTitle = game.title) { id ->
            ClientCommand.Boot(id = id, rev = library.rev, game = game.id)
        }
    }

    private fun dispatchCommand(
        kind: CommandKind,
        bootTitle: String? = null,
        build: (Long) -> ClientCommand,
    ) {
        val current = uiState as? UiState.Streaming ?: return
        val session = activeSession ?: return
        val serverState = current.serverState ?: return

        val alreadyBusy =
            when (kind) {
                CommandKind.BOOT ->
                    current.pendingCommands.values.any { it.kind == CommandKind.BOOT }
                CommandKind.SET_PAUSED ->
                    current.pendingCommands.values.any { it.kind == CommandKind.SET_PAUSED }
                CommandKind.SAVE_STATE,
                CommandKind.LOAD_STATE ->
                    current.pendingCommands.values.any {
                        it.kind == CommandKind.SAVE_STATE || it.kind == CommandKind.LOAD_STATE
                    }
                CommandKind.STOP,
                CommandKind.QUIT -> current.pendingCommands.values.any { it.kind.mayStopGame }
            }
        if (alreadyBusy) return

        val cmdId = nextCommandId++
        val command = build(cmdId)
        val requiredCap = ControlProtocol.requiredCapability(command)
        if (requiredCap !in serverState.capabilities) return

        val timeoutRunnable = Runnable {
            if (session === activeSession && !isFinishing && !isDestroyed) {
                resolveCommandResult(
                    ServerControlMessage.Result(
                        id = cmdId,
                        ok = false,
                        message = getString(R.string.command_no_response),
                    )
                )
            }
        }

        if (!session.sendCommand(command)) {
            return
        }

        val entry =
            PendingCommand(
                id = cmdId,
                kind = kind,
                bootTitle = bootTitle,
                timeoutRunnable = timeoutRunnable,
            )
        uiState = current.copy(pendingCommands = current.pendingCommands + (cmdId to entry))
        // Booting, stopping and quitting wait for the emulator to shut a game down.
        val timeoutMs = if (kind.mayStopGame) SLOW_COMMAND_TIMEOUT_MS else COMMAND_TIMEOUT_MS
        mainHandler.postDelayed(timeoutRunnable, timeoutMs)
        renderUi()
    }

    private fun resolveCommandResult(result: ServerControlMessage.Result) {
        val current = uiState as? UiState.Streaming ?: return
        val pending = current.pendingCommands[result.id] ?: return
        mainHandler.removeCallbacks(pending.timeoutRunnable)
        val remaining = current.pendingCommands - result.id

        var nextBrowsing = current.browsing
        var nextDrawerOpen = current.drawerOpen
        when (pending.kind) {
            CommandKind.BOOT -> {
                if (result.ok) {
                    nextBrowsing = false
                    nextDrawerOpen = false
                }
            }
            CommandKind.LOAD_STATE -> {
                if (result.ok) {
                    nextDrawerOpen = false
                }
            }
            CommandKind.QUIT -> {
                if (result.ok) {
                    cancelAndReturnToPicker()
                    return
                }
            }
            CommandKind.SET_PAUSED,
            CommandKind.SAVE_STATE,
            CommandKind.STOP -> Unit
        }

        uiState =
            current.copy(
                browsing = nextBrowsing,
                drawerOpen = nextDrawerOpen,
                pendingCommands = remaining,
            )

        if (result.message.isNotBlank()) {
            showResultPill(result.message, ok = result.ok)
        } else if (!result.ok) {
            showResultPill(getString(R.string.command_failed), ok = false)
        }
        renderUi()
    }

    private fun cancelPendingCommandTimeouts() {
        val current = uiState as? UiState.Streaming ?: return
        for (pending in current.pendingCommands.values) {
            mainHandler.removeCallbacks(pending.timeoutRunnable)
        }
    }

    private fun showResultPill(message: String, ok: Boolean) {
        mainHandler.removeCallbacks(hidePillRunnable)
        val density = resources.displayMetrics.density
        val borderColor = if (ok) 0xFF38D399.toInt() else 0xFFFF7B7B.toInt()
        resultPill.background =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * density
                setColor(0xF2161920.toInt())
                setStroke((1.2f * density).toInt().coerceAtLeast(1), borderColor)
            }
        resultPill.text = message
        resultPill.visibility = View.VISIBLE
        mainHandler.postDelayed(hidePillRunnable, RESULT_PILL_DURATION_MS)
    }

    private fun hideResultPill() {
        mainHandler.removeCallbacks(hidePillRunnable)
        if (::resultPill.isInitialized) {
            resultPill.visibility = View.GONE
        }
    }

    private fun enterPicker(errorMessage: String? = null) {
        cancelPendingCommandTimeouts()
        libraryView.reset()
        hideResultPill()
        uiState = UiState.Picker(errorMessage = errorMessage)
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        lastBackPressMs = 0L
        if (isStarted) {
            startDiscovery()
        }
        applyStateChrome()
        renderUi()
        renderHostList(discovery.currentServices())
    }

    private fun enterConnecting(endpoint: HostEndpoint, discoverForDhcp: Boolean) {
        val leavingPicker = uiState is UiState.Picker
        cancelPendingCommandTimeouts()
        libraryView.reset()
        hideResultPill()
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        lastBackPressMs = 0L
        uiState =
            UiState.Connecting(
                displayName = endpoint.displayName,
                host = endpoint,
                discoverForDhcp = discoverForDhcp,
            )
        if (discoverForDhcp) {
            if (isStarted) startDiscovery()
        } else {
            stopDiscovery()
        }
        applyStateChrome()
        renderUi()
        if (leavingPicker) {
            applyImmersiveMode()
        }
        maybeStartSession()
    }

    private fun enterResolvingService(service: NsdServiceInfo) {
        val leavingPicker = uiState is UiState.Picker
        cancelPendingCommandTimeouts()
        libraryView.reset()
        hideResultPill()
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        lastBackPressMs = 0L
        val label =
            service.serviceName.removePrefix(Protocol.SERVICE_NAME_PREFIX).ifEmpty {
                service.serviceName
            }
        uiState = UiState.Connecting(displayName = label, host = null, discoverForDhcp = false)
        applyStateChrome()
        renderUi()
        if (leavingPicker) {
            applyImmersiveMode()
        }

        discovery.resolve(
            service = service,
            onSuccess = { endpoint ->
                if (isFinishing || isDestroyed) return@resolve
                val current = uiState
                if (current is UiState.Connecting && current.host == null) {
                    enterConnecting(endpoint, discoverForDhcp = false)
                }
            },
            onFailure = { error ->
                if (isFinishing || isDestroyed) return@resolve
                val current = uiState
                if (current is UiState.Connecting && current.host == null) {
                    enterPicker(errorMessage = error)
                }
            },
        )
    }

    private fun enterReconnecting(host: HostEndpoint) {
        cancelPendingCommandTimeouts()
        libraryView.reset()
        hideResultPill()
        uiState = UiState.Reconnecting(host)
        reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
        lastBackPressMs = 0L
        if (isStarted) {
            startDiscovery()
        }
        applyStateChrome()
        renderUi()
        scheduleReconnect()
    }

    private fun submitManualIp() {
        val raw = manualIpInput.text?.toString().orEmpty()
        val endpoint = parseManualEndpoint(raw)
        if (endpoint == null) {
            uiState = UiState.Picker(errorMessage = getString(R.string.error_invalid_ip))
            renderUi()
            return
        }

        prefs.saveLastManualIp(raw.trim())
        hideIme()
        manualIpInput.clearFocus()
        applyImmersiveMode()
        enterConnecting(endpoint, discoverForDhcp = false)
    }

    private fun cancelAndReturnToPicker() {
        discovery.cancelResolve()
        cancelPendingCommandTimeouts()
        hideResultPill()
        stopCurrentSession(await = false)
        resumeHost = null
        enterPicker()
    }

    private fun maybeStartSession() {
        val targetHost = currentTargetHost() ?: return
        val surface = activeSurface ?: return
        if (!isStarted || activeSession != null) return

        mainHandler.removeCallbacks(reconnectRunnable)
        surfaceView.resetTouch()
        val session = StreamSession(targetHost, surface, sessionListener)
        activeSession = session
        session.start()
    }

    private fun stopCurrentSession(await: Boolean) {
        mainHandler.removeCallbacks(reconnectRunnable)
        cancelPendingCommandTimeouts()
        surfaceView.resetTouch()
        val old = activeSession
        activeSession = null
        val sessionToStop = old ?: stoppingSession
        if (old != null) {
            stoppingSession = old
        }
        if (await) {
            sessionToStop?.stopAndAwait(SURFACE_AWAIT_TIMEOUT_MS)
            if (stoppingSession === sessionToStop) {
                stoppingSession = null
            }
        } else {
            old?.stop()
        }
    }

    private fun pauseForBackground(awaitSurface: Boolean) {
        stopDiscovery()
        hideResultPill()
        stopCurrentSession(await = awaitSurface)
        libraryView.reset()

        when (val current = uiState) {
            is UiState.Streaming -> {
                if (resumeHost == null) {
                    resumeHost = current.host
                }
                uiState =
                    UiState.Connecting(
                        displayName = current.host.displayName,
                        host = current.host,
                        discoverForDhcp = true,
                    )
                applyStateChrome()
                renderUi()
            }
            is UiState.Reconnecting -> {
                if (resumeHost == null) {
                    resumeHost = current.host
                }
            }
            is UiState.Connecting -> {
                if (current.host != null) {
                    if (resumeHost == null) {
                        resumeHost = current.host
                    }
                } else {
                    uiState = UiState.Picker()
                    applyStateChrome()
                    renderUi()
                }
            }
            is UiState.Picker -> Unit
        }

        setKeepScreenOn(false)
    }

    private fun resumeIfReady() {
        if (!isStarted) return

        val pendingHost = resumeHost
        if (pendingHost != null) {
            if (activeSurface != null) {
                resumeHost = null
                enterConnecting(pendingHost, discoverForDhcp = true)
            }
            return
        }

        when (val current = uiState) {
            is UiState.Picker -> {
                startDiscovery()
                applyStateChrome()
                renderUi()
            }
            is UiState.Connecting -> {
                if (current.discoverForDhcp) startDiscovery()
                applyStateChrome()
                maybeStartSession()
            }
            is UiState.Reconnecting -> {
                startDiscovery()
                applyStateChrome()
                maybeStartSession()
            }
            is UiState.Streaming -> {
                applyStateChrome()
                renderUi()
            }
        }
    }

    private fun scheduleReconnect() {
        mainHandler.removeCallbacks(reconnectRunnable)
        val delay = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2L).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun maybeAutoResolveDhcpIp(service: NsdServiceInfo) {
        if (dhcpResolveAttempted) return
        val target =
            when (val current = uiState) {
                is UiState.Connecting -> if (current.discoverForDhcp) current.host else null
                is UiState.Reconnecting -> current.host
                else -> null
            } ?: return

        if (service.serviceName != target.name) return
        dhcpResolveAttempted = true

        discovery.resolve(
            service = service,
            onSuccess = { resolved ->
                if (isFinishing || isDestroyed) return@resolve
                val current = uiState
                val updatedState =
                    when {
                        current is UiState.Connecting &&
                            current.discoverForDhcp &&
                            current.host?.name == resolved.name ->
                            current.copy(displayName = resolved.displayName, host = resolved)
                        current is UiState.Reconnecting && current.host.name == resolved.name ->
                            UiState.Reconnecting(resolved)
                        else -> null
                    } ?: return@resolve

                val existing = currentTargetHost()
                if (
                    existing == null ||
                        existing.host != resolved.host ||
                        existing.port != resolved.port
                ) {
                    stopCurrentSession(await = false)
                    reconnectDelayMs = INITIAL_RECONNECT_DELAY_MS
                    uiState = updatedState
                    renderUi()
                    maybeStartSession()
                }
            },
            onFailure = { /* Continue retrying the last known address. */ },
        )
    }

    private fun currentTargetHost(): HostEndpoint? =
        when (val current = uiState) {
            is UiState.Connecting -> current.host
            is UiState.Reconnecting -> current.host
            is UiState.Streaming -> current.host
            is UiState.Picker -> null
        }

    private fun startDiscovery() {
        if (!discovery.isRunning) {
            dhcpResolveAttempted = false
            discovery.start()
        }
    }

    private fun stopDiscovery() {
        dhcpResolveAttempted = false
        discovery.stop()
    }

    private fun renderUi() {
        when (val current = uiState) {
            is UiState.Picker -> {
                overlayRoot.visibility = View.VISIBLE
                pickerSection.visibility = View.VISIBLE
                statusSection.visibility = View.GONE
                libraryView.visibility = View.GONE
                drawerView.visibility = View.GONE
                if (current.errorMessage.isNullOrBlank()) {
                    pickerError.visibility = View.GONE
                } else {
                    pickerError.text = current.errorMessage
                    pickerError.visibility = View.VISIBLE
                }
            }
            is UiState.Connecting -> {
                overlayRoot.visibility = View.VISIBLE
                pickerSection.visibility = View.GONE
                statusSection.visibility = View.VISIBLE
                libraryView.visibility = View.GONE
                drawerView.visibility = View.GONE
                statusMessage.text = getString(R.string.connecting_to, current.displayName)
                statusActionButton.text = getString(R.string.cancel)
            }
            is UiState.Streaming -> {
                overlayRoot.visibility = View.GONE
                renderStreamingUi(current)
            }
            is UiState.Reconnecting -> {
                overlayRoot.visibility = View.VISIBLE
                pickerSection.visibility = View.GONE
                statusSection.visibility = View.VISIBLE
                libraryView.visibility = View.GONE
                drawerView.visibility = View.GONE
                statusMessage.text = getString(R.string.reconnecting_to, current.host.displayName)
                statusActionButton.text = getString(R.string.switch_host)
            }
        }
    }

    private fun renderStreamingUi(current: UiState.Streaming) {
        val serverState = current.serverState
        if (serverState == null) {
            // Legacy/melonDS host without control messages: pure game surface.
            libraryView.visibility = View.GONE
            drawerView.visibility = View.GONE
            return
        }

        val pendingKinds = current.pendingCommands.values.map { it.kind }
        val stopOrQuitPending = CommandKind.STOP in pendingKinds || CommandKind.QUIT in pendingKinds

        val showLibrary = serverState.state == EmulationState.IDLE || current.browsing
        if (showLibrary) {
            val activeGameId =
                if (
                    serverState.state != EmulationState.IDLE &&
                        current.library != null &&
                        serverState.libraryRev == current.library.rev &&
                        serverState.gameId >= 0
                ) {
                    serverState.gameId
                } else {
                    -1
                }
            val runningTitle =
                if (serverState.state != EmulationState.IDLE) serverState.title else null
            val bootingTitle =
                current.pendingCommands.values
                    .firstOrNull { it.kind == CommandKind.BOOT }
                    ?.bootTitle
            libraryView.bind(
                hostName = current.host.displayName,
                snapshot = current.library,
                runningTitle = runningTitle,
                activeGameId = activeGameId,
                bootingTitle = bootingTitle,
                canQuit = ControlProtocol.CAP_QUIT in serverState.capabilities,
                quitEnabled = !stopOrQuitPending && bootingTitle == null,
            )
            libraryView.visibility = View.VISIBLE
            drawerView.visibility = View.GONE
            return
        }

        libraryView.visibility = View.GONE

        // Without video there is no game surface to show, so the controls are the screen.
        if (current.drawerOpen || !serverState.video) {
            drawerView.bind(
                hostName = current.host.displayName,
                state = serverState,
                pausePending = CommandKind.SET_PAUSED in pendingKinds,
                savePending = CommandKind.SAVE_STATE in pendingKinds,
                loadPending = CommandKind.LOAD_STATE in pendingKinds,
                stopOrQuitPending = stopOrQuitPending,
            )
            drawerView.visibility = View.VISIBLE
        } else {
            drawerView.visibility = View.GONE
        }
    }

    private fun renderHostList(services: List<NsdServiceInfo>) {
        hostListContainer.removeAllViews()

        // The last host stays reachable when discovery does not find it, e.g. a host entered by
        // IP. A discovered service of the same name replaces it: that one resolves the current
        // address and port.
        val lastHost = prefs.loadLastHost()
        if (lastHost != null && services.none { it.serviceName == lastHost.name }) {
            val address = "${lastHost.host}:${lastHost.port}"
            val description =
                if (lastHost.name == lastHost.host) {
                    address
                } else {
                    "${lastHost.displayName} ($address)"
                }
            addHostRow(getString(R.string.last_host, description)) {
                enterConnecting(lastHost, discoverForDhcp = true)
            }
        }

        for (service in services) {
            val label =
                service.serviceName.removePrefix(Protocol.SERVICE_NAME_PREFIX).ifEmpty {
                    service.serviceName
                }
            addHostRow(label) { enterResolvingService(service) }
        }
    }

    private fun addHostRow(label: String, onClick: () -> Unit) {
        val density = resources.displayMetrics.density
        val rowHeight = (48f * density).toInt()
        val padH = (14f * density).toInt()
        val marginBottom = (8f * density).toInt()
        val row =
            TextView(this).apply {
                text = label
                setTextColor(0xFFF2F4F8.toInt())
                textSize = 15f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                minHeight = rowHeight
                setBackgroundResource(R.drawable.bg_host_row)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        val lp =
            LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                .apply { bottomMargin = marginBottom }
        hostListContainer.addView(row, lp)
    }

    private fun applyStateChrome() {
        val keepScreenOn = uiState is UiState.Connecting || uiState is UiState.Streaming
        setKeepScreenOn(keepScreenOn)
        updateBackCallback()
    }

    private fun setKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    private fun hideIme() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(manualIpInput.windowToken, 0)
    }

    private fun handleBackAction() {
        when (val current = uiState) {
            is UiState.Connecting,
            is UiState.Reconnecting -> cancelAndReturnToPicker()
            is UiState.Streaming -> {
                val serverState = current.serverState
                when {
                    serverState == null -> {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastBackPressMs <= DOUBLE_BACK_WINDOW_MS) {
                            lastBackPressMs = 0L
                            cancelAndReturnToPicker()
                        } else {
                            lastBackPressMs = now
                            Toast.makeText(this, R.string.back_again_to_switch, Toast.LENGTH_SHORT)
                                .show()
                        }
                    }
                    serverState.state == EmulationState.IDLE -> {
                        cancelAndReturnToPicker()
                    }
                    current.browsing -> {
                        uiState = current.copy(browsing = false)
                        renderUi()
                    }
                    !serverState.video -> {
                        cancelAndReturnToPicker()
                    }
                    else -> {
                        val opening = !current.drawerOpen
                        if (opening) {
                            surfaceView.cancelActiveTouch()
                        }
                        uiState = current.copy(drawerOpen = opening)
                        renderUi()
                    }
                }
            }
            is UiState.Picker -> Unit
        }
    }

    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val shouldRegister = uiState !is UiState.Picker
        if (shouldRegister && !backCallbackRegistered) {
            val cb = backCallback ?: Api33Back.create(::handleBackAction).also { backCallback = it }
            Api33Back.register(this, cb)
            backCallbackRegistered = true
        } else if (!shouldRegister && backCallbackRegistered) {
            unregisterBackCallback()
        }
    }

    private fun unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val cb = backCallback
        if (backCallbackRegistered && cb != null) {
            runCatching { Api33Back.unregister(this, cb) }
        }
        backCallbackRegistered = false
    }

    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private object Api33Back {
        fun create(onBack: () -> Unit): OnBackInvokedCallback = OnBackInvokedCallback { onBack() }

        fun register(activity: Activity, callback: Any) {
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback as OnBackInvokedCallback,
            )
        }

        fun unregister(activity: Activity, callback: Any) {
            activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(
                callback as OnBackInvokedCallback
            )
        }
    }

    private companion object {
        const val INITIAL_RECONNECT_DELAY_MS = 500L
        const val MAX_RECONNECT_DELAY_MS = 2_000L
        const val DOUBLE_BACK_WINDOW_MS = 1_500L
        const val SURFACE_AWAIT_TIMEOUT_MS = 500L
        const val COMMAND_TIMEOUT_MS = 15_000L
        const val SLOW_COMMAND_TIMEOUT_MS = 60_000L
        const val RESULT_PILL_DURATION_MS = 1_800L
    }
}
