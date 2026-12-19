// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import android.annotation.TargetApi
import android.app.Activity
import android.content.res.Configuration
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity(), SurfaceHolder.Callback {

    private sealed interface UiState {
        data class Picker(val errorMessage: String? = null) : UiState

        data class Connecting(
            val displayName: String,
            val host: HostEndpoint?,
            val discoverForDhcp: Boolean,
        ) : UiState

        data class Streaming(val host: HostEndpoint) : UiState

        data class Reconnecting(val host: HostEndpoint) : UiState
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefs: HostPrefs
    private lateinit var discovery: HostDiscovery

    private lateinit var surfaceView: AspectRatioSurfaceView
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

    private var uiState: UiState = UiState.Picker()
    private var isStarted: Boolean = false
    private var activeSurface: Surface? = null
    private var activeSession: StreamSession? = null
    private var stoppingSession: StreamSession? = null
    private var resumeHost: HostEndpoint? = null

    private var reconnectDelayMs: Long = INITIAL_RECONNECT_DELAY_MS
    private var dhcpResolveAttempted: Boolean = false
    private var lastBackPressMs: Long = 0L

    private var backCallback: Any? = null
    private var backCallbackRegistered: Boolean = false

    private val reconnectRunnable = Runnable { maybeStartSession() }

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
                uiState = UiState.Streaming(session.endpoint)
                applyStateChrome()
                renderUi()
            }

            override fun onDisconnected(session: StreamSession, reason: String) {
                if (session !== activeSession || isFinishing || isDestroyed) return
                activeSession = null
                surfaceView.resetTouch()

                when (val current = uiState) {
                    is UiState.Connecting -> {
                        enterPicker(errorMessage = reason)
                    }
                    is UiState.Streaming -> {
                        enterReconnecting(current.host)
                    }
                    is UiState.Reconnecting -> {
                        scheduleReconnect()
                    }
                    is UiState.Picker -> Unit
                }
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

        surfaceView = findViewById(R.id.surface_view)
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
        overlayRoot.setOnApplyWindowInsetsListener { view, windowInsets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets =
                    windowInsets.getInsets(
                        WindowInsets.Type.displayCutout() or
                            WindowInsets.Type.systemBars() or
                            WindowInsets.Type.ime()
                    )
                view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            } else {
                @Suppress("DEPRECATION") val sysLeft = windowInsets.systemWindowInsetLeft
                @Suppress("DEPRECATION") val sysTop = windowInsets.systemWindowInsetTop
                @Suppress("DEPRECATION") val sysRight = windowInsets.systemWindowInsetRight
                @Suppress("DEPRECATION") val sysBottom = windowInsets.systemWindowInsetBottom
                val cutout = windowInsets.displayCutout
                view.setPadding(
                    maxOf(sysLeft, cutout?.safeInsetLeft ?: 0),
                    maxOf(sysTop, cutout?.safeInsetTop ?: 0),
                    maxOf(sysRight, cutout?.safeInsetRight ?: 0),
                    maxOf(sysBottom, cutout?.safeInsetBottom ?: 0),
                )
            }
            windowInsets
        }
    }

    private fun setupViews() {
        surfaceView.holder.addCallback(this)
        surfaceView.onTouchInput = { action, x, y -> activeSession?.sendTouch(action, x, y) }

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

    private fun enterPicker(errorMessage: String? = null) {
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
        if (resumeHost == null) {
            when (val current = uiState) {
                is UiState.Streaming -> resumeHost = current.host
                is UiState.Reconnecting -> resumeHost = current.host
                is UiState.Connecting -> {
                    if (current.host != null) {
                        resumeHost = current.host
                    } else {
                        uiState = UiState.Picker()
                        renderUi()
                    }
                }
                is UiState.Picker -> Unit
            }
        }

        stopDiscovery()
        stopCurrentSession(await = awaitSurface)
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
                statusMessage.text = getString(R.string.connecting_to, current.displayName)
                statusActionButton.text = getString(R.string.cancel)
            }
            is UiState.Streaming -> {
                overlayRoot.visibility = View.GONE
            }
            is UiState.Reconnecting -> {
                overlayRoot.visibility = View.VISIBLE
                pickerSection.visibility = View.GONE
                statusSection.visibility = View.VISIBLE
                statusMessage.text = getString(R.string.reconnecting_to, current.host.displayName)
                statusActionButton.text = getString(R.string.switch_host)
            }
        }
    }

    private fun renderHostList(services: List<NsdServiceInfo>) {
        hostListContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val rowHeight = (48f * density).toInt()
        val padH = (14f * density).toInt()
        val marginBottom = (8f * density).toInt()

        for (service in services) {
            val label =
                service.serviceName.removePrefix(Protocol.SERVICE_NAME_PREFIX).ifEmpty {
                    service.serviceName
                }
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
                    setOnClickListener { enterResolvingService(service) }
                }
            val lp =
                LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { bottomMargin = marginBottom }
            hostListContainer.addView(row, lp)
        }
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
        when (uiState) {
            is UiState.Connecting,
            is UiState.Reconnecting -> cancelAndReturnToPicker()
            is UiState.Streaming -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackPressMs <= DOUBLE_BACK_WINDOW_MS) {
                    lastBackPressMs = 0L
                    cancelAndReturnToPicker()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this, R.string.back_again_to_switch, Toast.LENGTH_SHORT).show()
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
    }
}
