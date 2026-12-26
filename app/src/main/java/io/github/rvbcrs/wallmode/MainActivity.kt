package io.github.rvbcrs.wallmode

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.os.BatteryManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.common.util.concurrent.SettableFuture
import io.github.rvbcrs.wallmode.databinding.ActivityMainBinding
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Calendar
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

private data class ActiveEventTakeover(
    val id: String,
    val url: String?,
    val actionCard: WallModeMqttCommand.ShowActionCard?,
    val camera: WallModeMqttCommand.ShowCamera?,
    val priority: Int,
    val returnUrl: String,
    val returnDisplayMode: String,
    val expiresAtElapsedRealtime: Long,
    val webContentReplaced: Boolean,
    /** The camera someone had opened on the screen before this event's camera; it comes back afterwards. */
    val resumeCamera: WallModeMqttCommand.ShowCamera? = null
)

class MainActivity : AppCompatActivity(), SensorEventListener {
    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: KioskPreferences
    private lateinit var announcementSpeaker: AnnouncementSpeaker
    private lateinit var bannerOverlay: BannerOverlay
    private var bannerTouchGesture = false

    private var webViewConfigured = false
    private var defaultWebViewUserAgent: String? = null
    private var currentEngine: BrowserEngine? = null
    private var activeSettings: KioskSettings? = null
    private var loadedDashboardUrl: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pendingRetry: Runnable? = null
    private var mainFrameLoadTimeout: Runnable? = null
    private var ambientDimRunnable: Runnable? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var watchdogJob: Job? = null
    private var maintenanceJob: Job? = null
    private var profileJob: Job? = null
    private var autoDiscoveryJob: Job? = null
    private var screensaverWeatherJob: Job? = null
    private var ambientBackgroundJob: Job? = null
    private var mqttStateJob: Job? = null
    private var activeEventTakeover: ActiveEventTakeover? = null
    private var eventTakeoverTimeout: Runnable? = null
    private var pendingScheduledProfile = false
    private var activeDashboardProfile: DashboardProfile? = null
    private var localControlServer: LocalControlServer? = null
    private var mqttManager: MqttManager? = null
    private var lightRing: LightRing? = null
    private lateinit var quickPanel: QuickPanelView
    private lateinit var cameraMenu: CameraMenuView
    /** Where a touch began on the top or bottom edge (raw), Y is NaN elsewhere; see [handleEdgeSwipe]. */
    private var edgeSwipeStartX = 0f
    private var edgeSwipeStartY = Float.NaN
    private var edgeSwipeFromTop = false
    private var consumeEdgeSwipe = false
    @Volatile private var builtInCardsOnlyOrigin: String? = null
    private var pendingLightRingPermissionRequest = false
    private var localControlServerPort = -1
    private var pendingPresenceWakePermissionRequest = false
    private var presenceWakePermissionAttempted = false
    private var pendingStartupCameraPermissionRequest = false
    private var presenceWakeAnalysis: ImageAnalysis? = null
    private var presenceWakeCameraProvider: ProcessCameraProvider? = null
    private var presenceWakeExecutor: ExecutorService? = null
    private var presenceWakeStartPending = false

    private var tapCount = 0
    private var firstTapAt = 0L
    private var networkWasLost = false
    private var networkCallbackRegistered = false
    private var watchdogFailureCount = 0
    private var isAmbientDimmed = false
    private var activityResumed = false
    private var updateCheckInProgress = false
    private var autoDiscoveryAttempted = false
    private var lastPresenceAnalysisAtMillis = 0L
    private var lastPresenceWakeAtMillis: Long? = null
    private var presenceWakeRequested = false
    private var consumeAmbientWakeGesture = false
    /** Swipes for the running Immich slideshow (+1 next, -1 previous); null when none runs. */
    private var slideshowSkips: Channel<Int>? = null
    private var slideshowSwipeStartX = Float.NaN
    private var slideshowSwipeStartY = Float.NaN
    private var ambientBackgroundRequest = 0
    private var ambientTransitionGeneration = 0
    private val mainFrameLoadState = MainFrameLoadState()

    private val presenceMotionDetector = MotionWakeDetector()
    private val proximityWakeGate = ProximityWakeGate()

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val grantedAll = result.values.all { it }

            pendingWebPermissionRequest?.let { request ->
                if (grantedAll) request.grant(request.resources) else request.deny()
            }
            pendingWebPermissionRequest = null

            if (pendingStartupCameraPermissionRequest) {
                pendingStartupCameraPermissionRequest = false
                if (result[Manifest.permission.CAMERA] == true) {
                    prefs.setPresenceWakeEnabled(true)
                    applyPresenceWakePolicy()
                } else {
                    prefs.recordLastLoadStatus("Startup camera permission denied")
                }
            }

            pendingLightRingPermissionRequest = false

            if (pendingPresenceWakePermissionRequest) {
                pendingPresenceWakePermissionRequest = false
                val cameraGranted = result[Manifest.permission.CAMERA] == true
                if (cameraGranted) {
                    applyPresenceWakePolicy()
                } else {
                    stopPresenceWakePipeline()
                    prefs.recordLastLoadStatus("Presence wake unavailable: camera permission denied")
                }
            }
        }

    private val settingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            applyWindowSettings()
            applySchedulers()
            refreshLocalControlServer()
            refreshMqttManager()
            if (result.resultCode == RESULT_OK &&
                result.data?.getBooleanExtra(SettingsActivity.EXTRA_EXIT_APP, false) == true
            ) {
                exitKioskNow()
                return@registerForActivityResult
            }

            if (result.resultCode == RESULT_OK &&
                result.data?.getBooleanExtra(SettingsActivity.EXTRA_RELOAD_NOW, false) == true
            ) {
                loadDashboard()
            }
        }

    private val connectivityManager: ConnectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    private val sensorManager: SensorManager by lazy {
        getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            mainHandler.post {
                mqttManager?.retryInitialConnection()
                publishMqttState()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    maybeAutoDiscoverAndConnect()
                }
            }
            if (networkWasLost) {
                networkWasLost = false
                prefs.recordNetworkState("available")
                mainHandler.postDelayed({
                    if (!isDestroyed) {
                        showRecoveryOverlay(getString(R.string.recovery_reconnected), "")
                        reloadCurrentTarget()
                    }
                }, QUICK_RELOAD_DELAY_MS)
            }
        }

        override fun onLost(network: android.net.Network) {
            networkWasLost = true
            prefs.recordNetworkState("lost")
            mainHandler.post {
                if (!isDestroyed) {
                    showRecoveryOverlay(
                        getString(R.string.recovery_network_lost),
                        getString(R.string.recovery_waiting)
                    )
                    scheduleRetry("Network lost")
                    publishMqttState()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClipboardGuard.installIfBroken(this)
        presenceWakePermissionAttempted = savedInstanceState?.getBoolean(STATE_PRESENCE_PERMISSION_ATTEMPTED) ?: false
        prefs = KioskPreferences(this)
        announcementSpeaker = AnnouncementSpeaker(this)
        prefs.applyThemeMode()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        bannerOverlay = BannerOverlay(binding.root) { noticeId, actionId ->
            mqttManager?.publishActionResponse(noticeId, actionId) == true
        }
        restoreEventTakeover(savedInstanceState)
        lightRing = LightRing.obtain(this)?.also { ring ->
            ring.onStateChanged = { json ->
                mainHandler.post {
                    mqttManager?.publishLightRingState(json)
                    quickPanel.showRing(json)
                }
            }
            binding.ambientScreensaver.onPhotoColor = ring::setPhotoColor
        }
        binding.ambientScreensaver.videoSound = prefs.slideshowVideoSound
        quickPanel = QuickPanelView(this, lightRing, prefs) { binding.ambientScreensaver.videoSound = it }
        binding.root.addView(quickPanel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        cameraMenu = CameraMenuView(this, { HomeAssistantClient(prefs.load().homeAssistantUrl, prefs.homeAssistantToken()) }, ::showMenuCamera)
        binding.root.addView(cameraMenu, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        binding.ambientScreensaver.onBackdrop = binding.nativeDashboard::setBackdrop
        binding.nativeDashboard.onCameraTap = { entityId, stream ->
            // The card's stream when it has one; the entity gives snapshots without it, or once an HLS address expires.
            showCameraTakeover(
                WallModeMqttCommand.ShowCamera(DASHBOARD_CAMERA_ID, entityId, stream,
                    MqttContract.DEFAULT_TAKEOVER_SECONDS, MqttContract.DEFAULT_TAKEOVER_PRIORITY)
            )
        }
        binding.nativeDashboard.onConfigLoaded = prefs::setNativeDashboardCache

        WebView.setWebContentsDebuggingEnabled(false)

        setupAdminGesture()
        registerNetworkMonitoring()
        applyWindowSettings()
        maybePromptStartupCameraPermission()
        refreshLocalControlServer()
        refreshMqttManager()
        applySchedulers()
        if (!resumeEventTakeover()) loadDashboard()
        maybeRunAutoUpdateCheck()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Back is intentionally ignored in kiosk mode.
            }
        })
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        updateDashboardCamera()
        prefs.applyThemeMode()
        applyWindowSettings()
        resetAmbientTimer()
        applyPresenceWakePolicy()
        refreshLocalControlServer()
        refreshMqttManager()
        maybeAutoDiscoverAndConnect()
        maybeRequestLightRingPermission()
    }

    /**
     * Frameo LED rings need the vendor light file kept in sync (see [LightRing]); on these
     * Android 6 frames that file lives on shared storage, which needs the legacy permission.
     */
    private fun maybeRequestLightRingPermission() {
        if (lightRing == null || Build.VERSION.SDK_INT > Build.VERSION_CODES.N_MR1) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (pendingLightRingPermissionRequest || pendingStartupCameraPermissionRequest ||
            pendingPresenceWakePermissionRequest || pendingWebPermissionRequest != null
        ) {
            return
        }
        pendingLightRingPermissionRequest = true
        permissionLauncher.launch(
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_PRESENCE_PERMISSION_ATTEMPTED, presenceWakePermissionAttempted)
        outState.putString(STATE_ACTIVE_PROFILE, activeDashboardProfile?.name)
        outState.putBoolean(STATE_PENDING_SCHEDULED_PROFILE, pendingScheduledProfile)
        activeEventTakeover?.let { takeover ->
            outState.putString(STATE_TAKEOVER_ID, takeover.id)
            outState.putString(STATE_TAKEOVER_URL, takeover.url)
            takeover.actionCard?.let { card ->
                outState.putString(STATE_TAKEOVER_CARD, actionCardPayload(card))
            }
            takeover.camera?.let { camera ->
                outState.putString(STATE_TAKEOVER_CAMERA, camera.entityId)
                outState.putString(STATE_TAKEOVER_STREAM, camera.stream)
            }
            outState.putInt(STATE_TAKEOVER_PRIORITY, takeover.priority)
            outState.putString(STATE_TAKEOVER_RETURN_URL, takeover.returnUrl)
            outState.putString(STATE_TAKEOVER_RETURN_MODE, takeover.returnDisplayMode)
            outState.putLong(STATE_TAKEOVER_EXPIRES_AT, takeover.expiresAtElapsedRealtime)
            outState.putString(STATE_TAKEOVER_RESUME_CAMERA, takeover.resumeCamera?.entityId)
            outState.putString(STATE_TAKEOVER_RESUME_STREAM, takeover.resumeCamera?.stream)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        super.onPause()
        activityResumed = false
        updateDashboardCamera()
        ambientDimRunnable?.let(mainHandler::removeCallbacks)
        ambientDimRunnable = null
        if (pendingStartupCameraPermissionRequest && autoDiscoveryJob?.isActive == true) {
            autoDiscoveryAttempted = false
        }
        autoDiscoveryJob?.cancel()
        stopAmbientBackground()
        presenceWakeRequested = false
        stopPresenceWakePipeline()
        sensorManager.unregisterListener(this)
        proximityWakeGate.reset()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && prefs.load().fullscreen) {
            enterImmersiveMode()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.actionMasked == MotionEvent.ACTION_DOWN) {
            bannerTouchGesture = bannerOverlay.containsTouch(ev.rawX, ev.rawY)
        }
        if (bannerTouchGesture) {
            // Banner controls do not wake or reset the screensaver underneath.
            val handled = super.dispatchTouchEvent(ev)
            if (ev?.actionMasked == MotionEvent.ACTION_UP || ev?.actionMasked == MotionEvent.ACTION_CANCEL) {
                bannerTouchGesture = false
            }
            return handled
        }
        if (ev != null && (quickPanel.isOpen || cameraMenu.isOpen)) {
            // The panel or menu takes every touch; using it counts as activity, but never wakes the slideshow beneath.
            if (!isAmbientDimmed) resetAmbientTimer()
            return super.dispatchTouchEvent(ev)
        }
        if (ev != null && handleEdgeSwipe(ev)) return true
        val skips = slideshowSkips
        if (ev != null && isAmbientDimmed && skips != null &&
            binding.ambientScreensaver.visibility == View.VISIBLE
        ) {
            // On the photo slideshow a sideways swipe changes photo, like the Nest Hub; only a tap wakes.
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    slideshowSwipeStartX = ev.rawX
                    slideshowSwipeStartY = ev.rawY
                }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.rawX - slideshowSwipeStartX
                    val dy = ev.rawY - slideshowSwipeStartY
                    if (abs(dx) >= SLIDESHOW_SWIPE_DP * resources.displayMetrics.density && abs(dx) > abs(dy) * 1.5f) {
                        skips.trySend(if (dx < 0) 1 else -1)
                    } else {
                        resetAmbientTimer()
                    }
                }
            }
            return true
        }
        if (ev != null && ev.actionMasked == MotionEvent.ACTION_DOWN && isAmbientDimmed) {
            consumeAmbientWakeGesture = true
            resetAmbientTimer()
        }
        if (consumeAmbientWakeGesture) {
            if (ev?.actionMasked == MotionEvent.ACTION_UP || ev?.actionMasked == MotionEvent.ACTION_CANCEL) {
                consumeAmbientWakeGesture = false
            }
            return true
        }
        resetAmbientTimer()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        super.onDestroy()
        bannerOverlay.dispose()
        announcementSpeaker.shutdown()
        autoDiscoveryJob?.cancel()
        profileJob?.cancel()
        screensaverWeatherJob?.cancel()
        stopAmbientBackground()
        mqttStateJob?.cancel()
        unregisterNetworkMonitoring()
        stopLocalControlServer()
        mqttManager?.stop()
        mqttManager = null
        lightRing?.onStateChanged = null
        presenceWakeRequested = false
        stopPresenceWakePipeline()
        sensorManager.unregisterListener(this)
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        binding.nativeDashboard.stop()
        binding.cameraTakeover.stop()
        destroyWebView()
        presenceWakeExecutor?.shutdown()
        presenceWakeExecutor = null
    }

    private fun setupAdminGesture() {
        binding.adminTapZone.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - firstTapAt > ADMIN_GESTURE_WINDOW_MS) {
                firstTapAt = now
                tapCount = 1
            } else {
                tapCount += 1
            }

            if (tapCount >= ADMIN_GESTURE_TAP_COUNT) {
                tapCount = 0
                firstTapAt = 0
                requestAdminAccess()
            }
        }
    }

    private fun requestAdminAccess() {
        val settings = prefs.load()
        val mustPrompt = prefs.hasAdminPassword() &&
            !settings.requirePasswordForExitOnly && !prefs.isAdminSessionStillValid(settings)

        if (!mustPrompt) {
            settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
            return
        }

        val dialogView = layoutInflater.inflate(R.layout.dialog_admin_password, null)
        val passwordInput = dialogView.findViewById<TextInputEditText>(R.id.input_admin_unlock_password)
        val passwordLayout =
            dialogView.findViewById<TextInputLayout>(R.id.input_layout_admin_unlock_password)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.enter_admin_password)
            .setView(dialogView)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.unlock, null)
            .create()

        dialog.setOnShowListener {
            passwordInput.requestFocus()
            val unlockButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val unlockLabel = getString(R.string.unlock)
            unlockButton.setOnClickListener {
                val candidate = passwordInput.text?.toString().orEmpty()
                passwordLayout.error = null
                if (candidate.isBlank()) {
                    passwordLayout.error = getString(R.string.invalid_admin_password)
                    return@setOnClickListener
                }
                unlockButton.isEnabled = false
                unlockButton.text = getString(R.string.verifying_password)

                scope.launch {
                    val verifiedCredential = withContext(Dispatchers.Default) {
                        prefs.verifyAdminPasswordForUnlock(candidate)
                    }
                    if (!dialog.isShowing) return@launch

                    unlockButton.isEnabled = true
                    unlockButton.text = unlockLabel

                    if (verifiedCredential != null && prefs.markAdminUnlockedNow(verifiedCredential)) {
                        dialog.dismiss()
                        settingsLauncher.launch(Intent(this@MainActivity, SettingsActivity::class.java))
                    } else {
                        passwordLayout.error = getString(R.string.invalid_admin_password)
                        passwordInput.text?.clear()
                    }
                }
            }
        }

        dialog.show()
    }

    private fun loadDashboard() {
        if (activeEventTakeover != null) {
            reloadCurrentTarget()
            return
        }
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = null

        val settings = prefs.load()
        val profile = dashboardProfileForLoad(
            scheduleEnabled = settings.scheduleProfilesEnabled,
            activeProfile = activeDashboardProfile,
            scheduledProfile = DashboardProfileSchedule.activeAtHour(
                Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
                settings
            )
        )
        val path = profile?.let { DashboardProfileSchedule.path(it, settings) }
            ?: settings.dashboardPath
        openDashboardUrl(prefs.buildDashboardUrl(settings, path), settings, profile)
    }

    private fun openDashboardUrl(
        url: String,
        settings: KioskSettings = prefs.load(),
        profile: DashboardProfile? = null
    ) {
        val takeoverCancelled = cancelEventTakeover()
        pendingScheduledProfile = false
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = null
        activeDashboardProfile = profile
        loadWebUrl(url, settings, rememberAsDashboard = true)
        if (takeoverCancelled) resetAmbientTimer()
    }

    private fun loadWebUrl(url: String, settings: KioskSettings, rememberAsDashboard: Boolean) {
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = null
        activeSettings = settings
        applyLockTaskMode(settings)
        switchEngine(settings.browserEngine)

        if (rememberAsDashboard) {
            loadedDashboardUrl = url
            prefs.recordLastUrl(url)
        }
        prefs.recordLastEngine(settings.browserEngine)
        if (rememberAsDashboard && settings.nativeDashboard) {
            showNativeDashboard(settings)
            return
        }
        hideNativeDashboard()
        beginMainFrameLoad(url)

        binding.webView.stopLoading()
        applyWebEngineProfile(settings)
        binding.webView.loadUrl(url)
        publishMqttState()
    }

    private fun showNativeDashboard(settings: KioskSettings) {
        cancelMainFrameLoadTimeout()
        binding.webView.stopLoading()
        binding.webView.loadUrl("about:blank")
        binding.webView.visibility = View.GONE
        binding.dashboardFallback.visibility = View.GONE
        binding.recoveryOverlay.visibility = View.GONE
        binding.nativeDashboard.visibility = View.VISIBLE
        binding.nativeDashboard.start(
            NativeDashboardConfig(
                baseUrl = settings.homeAssistantUrl,
                token = prefs.homeAssistantToken(),
                dashboardPath = settings.nativeDashboardPath,
                cachedConfig = prefs.nativeDashboardCache(settings.nativeDashboardPath),
                cameraStream = prefs.nativeCameraStream(),
                agendaFollowsCard = settings.nativeAgendaFollowsCard,
            )
        )
        updateDashboardCamera()
        prefs.recordLastLoadStatus("native")
        publishMqttState()
    }

    /**
     * The frame decodes one live video at a time in practice: the dashboard camera plays only while the
     * dashboard has the screen to itself, so not under the slideshow or a camera takeover.
     */
    private fun updateDashboardCamera() {
        binding.nativeDashboard.setCameraActive(
            activityResumed && !isAmbientDimmed && binding.cameraTakeover.visibility != View.VISIBLE
        )
    }

    private fun hideNativeDashboard() {
        if (binding.nativeDashboard.visibility != View.VISIBLE) return
        binding.nativeDashboard.stop()
        binding.nativeDashboard.visibility = View.GONE
        binding.webView.visibility = View.VISIBLE
    }

    private fun maybeAutoDiscoverAndConnect() {
        val settings = prefs.load()
        if (autoDiscoveryAttempted || !KioskPreferences.shouldAutoDiscoverHomeAssistant(
                settings.autoDiscoverHomeAssistant, settings.homeAssistantUrl
            ) || connectivityManager.activeNetwork == null
        ) {
            return
        }

        autoDiscoveryAttempted = true
        val startupDashboardUrl = loadedDashboardUrl
        autoDiscoveryJob = scope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching { HomeAssistantDiscovery.discover(this@MainActivity) }.getOrNull()
            } ?: return@launch

            val current = prefs.load()
            // A settings edit, manual navigation or event view wins over a late network result.
            if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                current != settings || loadedDashboardUrl != startupDashboardUrl || activeEventTakeover != null
            ) return@launch
            val normalizedCurrent = KioskPreferences.normalizeBaseUrl(current.homeAssistantUrl)
            if (normalizedCurrent.equals(found.baseUrl, ignoreCase = true)) {
                return@launch
            }

            val updated = current.copy(homeAssistantUrl = found.baseUrl)
            prefs.save(updated)
            prefs.recordLastLoadStatus("Auto discovery connected: ${found.baseUrl} (startup)")
            loadDashboard()
            Toast.makeText(
                this@MainActivity,
                getString(R.string.discovery_connected_toast, found.baseUrl),
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun switchEngine(engine: BrowserEngine) {
        currentEngine = engine
        configureWebViewIfNeeded()
    }

    private fun configureWebViewIfNeeded() {
        if (webViewConfigured) {
            return
        }
        webViewConfigured = true

        binding.webView.apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                settings.safeBrowsingEnabled = true
            }
            settings.mediaPlaybackRequiresUserGesture = false

            CookieManager.getInstance().setAcceptCookie(true)
            defaultWebViewUserAgent = settings.userAgentString

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        if (!isTrustedOrigin(request.origin?.toString())) {
                            request.deny()
                            return@runOnUiThread
                        }

                        val requiredPermissions =
                            mapWebResourcesToAndroidPermissions(request.resources)
                        if (requiredPermissions.isEmpty() || hasAllPermissions(requiredPermissions)) {
                            request.grant(request.resources)
                            return@runOnUiThread
                        }

                        pendingWebPermissionRequest?.deny()
                        pendingWebPermissionRequest = request
                        permissionLauncher.launch(requiredPermissions)
                    }
                }
            }

            webViewClient = object : WebViewClient() {
                // Runs on a WebView background thread.
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val origin = builtInCardsOnlyOrigin ?: return null
                    if (request.isForMainFrame || !DashboardResourceFilter.shouldSkip(request.url.toString(), origin)) return null
                    return WebResourceResponse("text/javascript", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    if (url.isNullOrBlank()) return
                    if (mainFrameLoadState.isLoading && mainFrameLoadState.isCurrentUrl(url)) {
                        // The explicit load is already tracked; WebView.url can still point at the old page here.
                    } else if (mainFrameCallbackMatches(url, view.url) && mainFrameLoadState.isLoading) {
                        mainFrameLoadState.updateCurrentUrl(url)
                    } else if (mainFrameCallbackMatches(url, view.url)) {
                        beginMainFrameLoad(url)
                    } else {
                        return
                    }
                    prefs.recordLastLoadStatus("loading")
                    publishMqttState()
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (!mainFrameLoadState.isVisible || !mainFrameLoadState.isCurrentUrl(url)) return
                    if (activeEventTakeover == null && prefs.load().homeAssistantKioskMode) {
                        view.evaluateJavascript(HomeAssistantKiosk.SCRIPT, null)
                    }
                    if (activeEventTakeover == null && !url.isNullOrBlank()) {
                        loadedDashboardUrl = url
                        prefs.recordLastUrl(url)
                    }
                    prefs.recordLastLoadStatus("loaded")
                    publishMqttState()
                }

                override fun onPageCommitVisible(view: WebView, url: String?) {
                    if (!mainFrameLoadState.markVisible(url)) return
                    cancelMainFrameLoadTimeout()
                    pendingRetry?.let(mainHandler::removeCallbacks)
                    pendingRetry = null
                    binding.dashboardFallback.visibility = View.GONE
                    binding.recoveryOverlay.visibility = View.GONE
                    if (activeEventTakeover == null && !url.isNullOrBlank()) {
                        loadedDashboardUrl = url
                        prefs.recordLastUrl(url)
                    }
                    prefs.recordLastLoadStatus("visible")
                    publishMqttState()
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    if (!request.isForMainFrame) {
                        return false
                    }
                    return if (isAllowedTopLevelUrl(request.url?.toString())) {
                        beginMainFrameLoad(request.url?.toString())
                        false
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.blocked_navigation),
                            Toast.LENGTH_SHORT
                        ).show()
                        true
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        handleMainFrameFailure(
                            "WebView load error: ${error.description}",
                            request.url?.toString()
                        )
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                        handleMainFrameFailure(
                            "WebView HTTP ${errorResponse.statusCode}",
                            request.url?.toString()
                        )
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: android.webkit.RenderProcessGoneDetail
                ): Boolean {
                    prefs.recordCrash("WebView render process gone")
                    handleMainFrameFailure("WebView render process gone", force = true)
                    mainHandler.post { if (!isDestroyed) recreate() }
                    return true
                }
            }
        }
    }

    private fun applyWebEngineProfile(settings: KioskSettings) {
        builtInCardsOnlyOrigin = settings.homeAssistantUrl.takeIf { settings.builtInCardsOnly }
        val webSettings = binding.webView.settings
        if (defaultWebViewUserAgent.isNullOrBlank()) {
            defaultWebViewUserAgent = webSettings.userAgentString
        }

        webSettings.mediaPlaybackRequiresUserGesture = !settings.autoplayEnabled
        webSettings.mixedContentMode = if (settings.allowMixedContent) {
            WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        } else {
            WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(
            binding.webView,
            settings.allowThirdPartyCookies
        )

        val defaultUa = defaultWebViewUserAgent ?: webSettings.userAgentString.orEmpty()
        val customUa = settings.customUserAgent.trim()
        webSettings.userAgentString = when {
            customUa.isNotBlank() -> customUa
            settings.desktopMode -> DESKTOP_UA
            settings.browserEngine == BrowserEngine.CHROMIUM_CUSTOM_TAB -> forceChromiumLikeUserAgent(defaultUa)
            else -> defaultUa
        }
    }

    private fun forceChromiumLikeUserAgent(base: String): String {
        if (base.isBlank()) {
            return CHROMIUM_FALLBACK_UA
        }
        return base.replace("; wv", "").replace(" wv", "")
    }

    private fun hasAllPermissions(permissions: Array<String>): Boolean {
        return permissions.all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun mapWebResourcesToAndroidPermissions(resources: Array<String>): Array<String> {
        val permissions = linkedSetOf<String>()
        if (resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
            permissions += Manifest.permission.CAMERA
        }
        if (resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
            permissions += Manifest.permission.RECORD_AUDIO
        }
        return permissions.toTypedArray()
    }

    private fun isAllowedTopLevelUrl(url: String?): Boolean {
        val scheme = parseUri(url)?.scheme?.lowercase() ?: return false
        return scheme == "http" || scheme == "https"
    }

    private fun isTrustedOrigin(candidateUrl: String?): Boolean {
        val candidateHost = parseUri(candidateUrl)?.host?.lowercase() ?: return false
        val configuredHost = configuredHomeAssistantHost() ?: return false
        return candidateHost == configuredHost
    }

    private fun configuredHomeAssistantHost(): String? {
        val baseUrl = KioskPreferences.normalizeBaseUrl(
            (activeSettings ?: prefs.load()).homeAssistantUrl
        )
        return parseUri(baseUrl)?.host?.lowercase()
    }

    private fun parseUri(url: String?): Uri? {
        if (url.isNullOrBlank()) {
            return null
        }
        return runCatching { Uri.parse(url) }.getOrNull()
    }

    private fun destroyWebView() {
        if (!webViewConfigured) {
            return
        }
        binding.webView.apply {
            stopLoading()
            webChromeClient = null
            webViewClient = WebViewClient()
            destroy()
        }
        webViewConfigured = false
    }

    private fun applyWindowSettings() {
        val settings = prefs.load()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (settings.fullscreen) {
            enterImmersiveMode()
        } else {
            exitImmersiveMode()
        }

        val tapZoneParams = binding.adminTapZone.layoutParams as FrameLayout.LayoutParams
        tapZoneParams.gravity = when (settings.adminButtonCorner) {
            AdminButtonCorner.TOP_LEFT -> Gravity.TOP or Gravity.START
            AdminButtonCorner.TOP_RIGHT -> Gravity.TOP or Gravity.END
            AdminButtonCorner.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
            AdminButtonCorner.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
        }
        binding.adminTapZone.layoutParams = tapZoneParams

        applyLockTaskMode(settings)
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun exitImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowInsetsControllerCompat(window, window.decorView).show(
            WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
        )
    }

    private fun applyLockTaskMode(settings: KioskSettings) {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(this, KioskDeviceAdminReceiver::class.java)
        val isDeviceOwner = dpm.isDeviceOwnerApp(packageName)

        if (settings.lockTaskMode) {
            if (isDeviceOwner) {
                runCatching {
                    dpm.setLockTaskPackages(admin, arrayOf(packageName))
                }.onFailure { error ->
                    prefs.recordWatchdogState("lock-task policy failed: ${error.message}")
                }
            }

            val permitted = dpm.isLockTaskPermitted(packageName) || isDeviceOwner
            if (permitted && !isLockTaskModeRunning()) {
                runCatching { startLockTask() }.onFailure { error ->
                    prefs.recordWatchdogState("lock-task start failed: ${error.message}")
                }
            }
        } else {
            attemptStopLockTaskIfRunning()
        }
    }

    private fun attemptStopLockTaskIfRunning() {
        if (!isLockTaskModeRunning()) {
            return
        }
        runCatching { stopLockTask() }.onFailure {
            // Ignore, app may not own lock task in this state.
        }
    }

    private fun isLockTaskModeRunning(): Boolean {
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return activityManager.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    private fun applySchedulers() {
        scheduleProfileSwitching()
        scheduleMaintenanceWindow()
        scheduleWatchdog()
        resetAmbientTimer()
        applyPresenceWakePolicy()
    }

    private fun scheduleProfileSwitching() {
        profileJob?.cancel()
        val currentSettings = prefs.load()
        if (!currentSettings.scheduleProfilesEnabled) {
            pendingScheduledProfile = false
            return
        }
        profileJob = scope.launch {
            while (isActive) {
                val settings = prefs.load()
                if (!settings.scheduleProfilesEnabled) break
                delay(millisUntilNextProfile(settings))
                if (!isActive) break
                if (activeEventTakeover == null) {
                    loadDashboard()
                } else {
                    pendingScheduledProfile = true
                }
            }
        }
    }

    private fun millisUntilNextProfile(settings: KioskSettings): Long {
        val now = Calendar.getInstance()
        val next = listOf(
            settings.homeStartHour,
            settings.wallStartHour,
            settings.nightStartHour
        ).distinct().minOf { startHour ->
            Calendar.getInstance().apply {
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                set(Calendar.HOUR_OF_DAY, startHour)
                set(Calendar.MINUTE, 0)
                if (!after(now)) add(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
        }
        return maxOf(1_000L, next - now.timeInMillis)
    }

    private fun scheduleMaintenanceWindow() {
        maintenanceJob?.cancel()
        val settings = prefs.load()
        if (!settings.maintenanceEnabled) {
            return
        }

        maintenanceJob = scope.launch {
            while (isActive) {
                val delayMillis = millisUntilNextMaintenance(settings)
                delay(delayMillis)
                if (!isActive) break

                prefs.recordLastLoadStatus("Maintenance refresh")
                showRecoveryOverlay(
                    getString(R.string.recovery_maintenance),
                    getString(R.string.recovery_maintenance_desc)
                )
                clearActiveEngineCache()
                reloadCurrentTarget()
            }
        }
    }

    private fun millisUntilNextMaintenance(settings: KioskSettings): Long {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            set(Calendar.HOUR_OF_DAY, settings.maintenanceHour)
            set(Calendar.MINUTE, settings.maintenanceMinute)
            if (before(now)) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return maxOf(60_000L, next.timeInMillis - now.timeInMillis)
    }

    private fun clearActiveEngineCache() {
        binding.webView.clearCache(true)
    }

    private fun scheduleWatchdog() {
        watchdogJob?.cancel()
        watchdogFailureCount = 0
        val settings = prefs.load()
        if (!settings.watchdogEnabled) {
            return
        }

        watchdogJob = scope.launch {
            while (isActive) {
                delay(settings.watchdogPingIntervalSeconds * 1_000L)
                val currentSettings = prefs.load()
                if (!currentSettings.watchdogEnabled) break

                val pingUrl = buildWatchdogUrl(currentSettings)
                val healthy = withContext(Dispatchers.IO) { pingUrl(pingUrl) }
                if (healthy) {
                    watchdogFailureCount = 0
                    prefs.recordWatchdogState("ok")
                    if (binding.recoveryOverlay.visibility == View.VISIBLE) {
                        showRecoveryOverlay(getString(R.string.recovery_back_online), pingUrl)
                        mainHandler.postDelayed({ binding.recoveryOverlay.visibility = View.GONE }, 1_800L)
                    }
                } else {
                    watchdogFailureCount += 1
                    prefs.recordWatchdogState("fail($watchdogFailureCount)")
                    showRecoveryOverlay(getString(R.string.recovery_service_unreachable), pingUrl)
                    if (currentSettings.autoReloadOnFailure && watchdogFailureCount >= 2) {
                        scheduleRetry("Watchdog ping failure")
                    }
                    if (watchdogFailureCount >= 4) {
                        recreateCurrentEngine(deferDuringTakeover = true)
                    }
                }
            }
        }
    }

    private fun buildWatchdogUrl(settings: KioskSettings): String {
        val base = KioskPreferences.normalizeBaseUrl(settings.homeAssistantUrl).trimEnd('/')
        val path = KioskPreferences.normalizeDashboardPath(settings.watchdogPingPath)
        return if (path.isBlank()) base else "$base/$path"
    }

    private fun pingUrl(url: String): Boolean {
        return runCatching {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6_000
                readTimeout = 6_000
                instanceFollowRedirects = true
            }
            connection.connect()
            val code = connection.responseCode
            connection.disconnect()
            // Any HTTP response means the server is reachable; treat only transport failures as unreachable.
            code in 100..499
        }.getOrDefault(false)
    }

    private fun recreateCurrentEngine(deferDuringTakeover: Boolean = false) {
        if (deferDuringTakeover && activeEventTakeover != null) return
        recreate()
    }

    private fun resetAmbientTimer() {
        ambientDimRunnable?.let(mainHandler::removeCallbacks)
        ambientDimRunnable = null
        if (isAmbientDimmed) leaveAmbientMode()
        if (activeEventTakeover != null) return
        val settings = prefs.load()
        if (!settings.ambientModeEnabled) {
            return
        }

        ambientDimRunnable = Runnable { enterAmbientMode(settings, settings.ambientScreensaverEnabled) }
        mainHandler.postDelayed(ambientDimRunnable!!, settings.ambientDimAfterSeconds * 1_000L)
    }

    /**
     * Tracks a swipe down from the top edge (quick panel) or up from the bottom edge (camera menu, once
     * cameras are chosen for it) and opens it once the swipe is long enough; the screen beneath gets a
     * cancel. Returns true while the gesture belongs to the panel or menu.
     */
    private fun handleEdgeSwipe(ev: MotionEvent): Boolean {
        val density = resources.displayMetrics.density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                consumeEdgeSwipe = false
                edgeSwipeFromTop = ev.rawY <= EDGE_SWIPE_START_DP * density
                // Newer Android keeps the lowest strip for its own home swipe: start above that there.
                val homeSwipe = ViewCompat.getRootWindowInsets(binding.root)
                    ?.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())?.bottom ?: 0
                val fromBottom = ev.rawY >= binding.root.height - homeSwipe - EDGE_SWIPE_START_DP * density
                edgeSwipeStartX = ev.rawX
                edgeSwipeStartY = if (edgeSwipeFromTop || fromBottom) ev.rawY else Float.NaN
            }
            MotionEvent.ACTION_MOVE -> if (!edgeSwipeStartY.isNaN() && (
                    if (edgeSwipeFromTop) ev.rawY - edgeSwipeStartY >= QUICK_PANEL_OPEN_DP * density
                    // Early, or the dashboard scrolls along; but dragging a slider sideways is not a swipe up.
                    else edgeSwipeStartY - ev.rawY >= max(CAMERA_MENU_OPEN_DP * density, abs(ev.rawX - edgeSwipeStartX))
                )
            ) {
                edgeSwipeStartY = Float.NaN
                val cameras = if (edgeSwipeFromTop) emptyList() else prefs.cameraMenu().filter { it.shown }
                if (!edgeSwipeFromTop && cameras.isEmpty()) return false
                consumeEdgeSwipe = true
                consumeAmbientWakeGesture = false
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                if (edgeSwipeFromTop) quickPanel.open() else cameraMenu.open(cameras)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                edgeSwipeStartY = Float.NaN
                if (consumeEdgeSwipe) {
                    consumeEdgeSwipe = false
                    return true
                }
            }
        }
        return consumeEdgeSwipe
    }

    private fun enterAmbientMode(settings: KioskSettings, showScreensaver: Boolean) {
        quickPanel.close()
        cameraMenu.close()
        val transition = ++ambientTransitionGeneration
        binding.ambientScreensaver.animate().cancel()
        applyAmbientBrightness(settings)
        presenceMotionDetector.reset()
        lastPresenceAnalysisAtMillis = 0L
        isAmbientDimmed = true
        updateDashboardCamera()
        if (showScreensaver) {
            binding.ambientScreensaver.scene = settings.ambientScene
            binding.ambientScreensaver.photoClockMode =
                settings.ambientBackgroundMode == AmbientBackgroundMode.IMMICH_ALBUM
            startAmbientBackground(settings)
            binding.ambientScreensaver.apply {
                alpha = 0f
                scaleX = 0.985f
                scaleY = 0.985f
                visibility = View.VISIBLE
                animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setStartDelay(80L)
                    .setDuration(420L)
                    .withEndAction {
                        if (transition == ambientTransitionGeneration) {
                            alpha = 1f
                            scaleX = 1f
                            scaleY = 1f
                        }
                    }
                    .start()
            }
            binding.adminTapZone.bringToFront()
            if (wantsScreensaverWeather(settings)) startScreensaverWeather(settings)
            mainHandler.postDelayed({
                if (isAmbientDimmed) applyAmbientBrightness()
            }, 600L)
        } else {
            stopAmbientBackground()
            binding.ambientScreensaver.visibility = View.GONE
        }
        publishMqttState()
    }

    private fun leaveAmbientMode() {
        val wasAmbient = isAmbientDimmed
        lightRing?.setPhotoColor(null)
        screensaverWeatherJob?.cancel()
        screensaverWeatherJob = null
        cancelAmbientBackgroundLoading()
        isAmbientDimmed = false
        updateDashboardCamera()
        val screensaver = binding.ambientScreensaver
        val transition = ++ambientTransitionGeneration
        screensaver.animate().cancel()
        if (wasAmbient && screensaver.visibility == View.VISIBLE) {
            screensaver.animate()
                .alpha(0f)
                .scaleX(0.99f)
                .scaleY(0.99f)
                .setStartDelay(0L)
                .setDuration(280L)
                .withEndAction {
                    if (transition == ambientTransitionGeneration) {
                        screensaver.visibility = View.GONE
                        screensaver.alpha = 1f
                        screensaver.scaleX = 1f
                        screensaver.scaleY = 1f
                        screensaver.photoClockMode = false
                        screensaver.releaseCustomMedia()
                        setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                    }
                }
                .start()
        } else {
            screensaver.visibility = View.GONE
            screensaver.alpha = 1f
            screensaver.scaleX = 1f
            screensaver.scaleY = 1f
            screensaver.photoClockMode = false
            screensaver.releaseCustomMedia()
            setWindowBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        }
        if (wasAmbient) publishMqttState()
    }

    private fun startAmbientBackground(settings: KioskSettings) {
        stopAmbientBackground()
        when (settings.ambientBackgroundMode) {
            AmbientBackgroundMode.BUILT_IN -> binding.ambientScreensaver.useBuiltInBackground()
            AmbientBackgroundMode.BUNDLED_IMAGE -> {
                binding.ambientScreensaver.showBundledImage()
            }
            AmbientBackgroundMode.BUNDLED_VIDEO -> {
                binding.ambientScreensaver.showBundledVideo()
            }
            AmbientBackgroundMode.VIDEO_URL -> {
                binding.ambientScreensaver.showCustomVideo(settings.ambientBackgroundUrl)
            }
            AmbientBackgroundMode.IMAGE_URL -> {
                binding.ambientScreensaver.useBuiltInBackground()
                val request = ++ambientBackgroundRequest
                ambientBackgroundJob = scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        AmbientImageLoader.load(settings.ambientBackgroundUrl)
                    }
                    if (request != ambientBackgroundRequest || !isAmbientDimmed ||
                        binding.ambientScreensaver.visibility != View.VISIBLE
                    ) {
                        result.getOrNull()?.recycle()
                        return@launch
                    }
                    result.onSuccess { binding.ambientScreensaver.showCustomImage(it) }
                        .onFailure { Log.w(TAG, "Ambient image load failed", it) }
                }
            }
            AmbientBackgroundMode.IMMICH_ALBUM -> startImmichSlideshow(settings)
        }
    }

    private fun startImmichSlideshow(settings: KioskSettings) {
        binding.ambientScreensaver.useBuiltInBackground()
        val request = ++ambientBackgroundRequest
        val skips = Channel<Int>(Channel.CONFLATED).also { slideshowSkips = it }
        ambientBackgroundJob = scope.launch {
            val history = SlideshowHistory<ImmichAsset>()
            var queue = emptyList<ImmichAsset>().iterator()
            var lastShown: ImmichAsset? = null
            var step = 1 // +1 next photo, -1 previous (a swipe), from history before the album
            var consecutiveFailures = 0
            var pendingBitmap: Bitmap? = null
            try {
                while (isActive && request == ambientBackgroundRequest && isAmbientDimmed) {
                    var videoEnd: CompletableDeferred<Unit>? = null
                    var asset = if (step < 0) history.back() else history.forward()
                    val isNew = asset == null && step > 0
                    if (isNew) {
                        if (!queue.hasNext()) {
                            val assets = withContext(Dispatchers.IO) {
                                ImmichPhotoSource.loadAssets(settings.ambientImmichShareUrl)
                            }.getOrNull()
                            if (assets.isNullOrEmpty()) {
                                Log.w(TAG, "Immich album is temporarily unavailable or empty")
                                delay(IMMICH_RETRY_DELAY_MS)
                                continue
                            }
                            queue = shuffledWithoutImmediateRepeat(assets, lastShown).iterator()
                        }
                        asset = queue.next()
                    }
                    if (asset != null) {
                        val loaded = withContext(Dispatchers.IO) {
                            ImmichPhotoSource.loadThumbnail(settings.ambientImmichShareUrl, asset.id)
                        }.getOrNull()
                        if (loaded == null) {
                            consecutiveFailures++
                            delay(IMMICH_THUMBNAIL_RETRY_DELAY_MS * consecutiveFailures)
                            if (consecutiveFailures >= 3) {
                                consecutiveFailures = 0
                                queue = emptyList<ImmichAsset>().iterator() // reload the album
                            }
                            step = 1
                            continue
                        }
                        consecutiveFailures = 0
                        pendingBitmap = loaded
                        if (request != ambientBackgroundRequest || !isAmbientDimmed ||
                            binding.ambientScreensaver.visibility != View.VISIBLE
                        ) break

                        binding.ambientScreensaver.showCustomImage(
                            loaded,
                            caption = photoCaption(asset.takenOn, asset.place)
                        )
                        pendingBitmap = null
                        lastShown = asset
                        if (isNew) history.add(asset)
                        // A video plays over its poster photo, but never under a camera that needs the decoder.
                        val video = if (asset.isVideo && binding.cameraTakeover.visibility != View.VISIBLE) {
                            ImmichPhotoSource.videoSource(settings.ambientImmichShareUrl, asset.id).getOrNull()
                        } else {
                            null
                        }
                        videoEnd = video?.let { (url, headers) ->
                            CompletableDeferred<Unit>().also { ended ->
                                binding.ambientScreensaver.playSlideshowVideo(url, headers) { ended.complete(Unit) }
                            }
                        }
                    }
                    // A swipe cuts the wait short; otherwise the next photo comes after the interval or,
                    // like Frameo's "Play once", when a longer video has played to its end.
                    step = withTimeoutOrNull(settings.ambientPhotoIntervalSeconds * 1_000L) { skips.receive() }
                        ?: videoEnd?.let { ended ->
                            // ponytail: fixed cap for a stream that stalls without an error; use Immich's duration if real videos run longer.
                            withTimeoutOrNull(SLIDESHOW_VIDEO_MAX_MS) {
                                select<Int> {
                                    skips.onReceive { it }
                                    ended.onAwait { 1 }
                                }
                            }
                        }
                        ?: 1
                }
            } finally {
                pendingBitmap?.takeIf { !it.isRecycled }?.recycle()
            }
        }
    }

    private fun <T> shuffledWithoutImmediateRepeat(
        assets: List<T>,
        previous: T?
    ): List<T> {
        val shuffled = assets.shuffled().toMutableList()
        if (shuffled.size > 1 && shuffled.firstOrNull() == previous) {
            val replacement = shuffled.indexOfFirst { it != previous }
            java.util.Collections.swap(shuffled, 0, replacement)
        }
        return shuffled
    }

    private fun stopAmbientBackground() {
        cancelAmbientBackgroundLoading()
        binding.ambientScreensaver.releaseCustomMedia()
    }

    private fun cancelAmbientBackgroundLoading() {
        slideshowSkips = null
        ambientBackgroundRequest++
        ambientBackgroundJob?.cancel()
        ambientBackgroundJob = null
    }

    /** Clock + weather draws weather unless it shows Immich photos; the Photo frame draws it beside the clock. */
    private fun wantsScreensaverWeather(settings: KioskSettings): Boolean =
        settings.ambientScene == AmbientScene.PHOTO_FRAME ||
            settings.ambientScene == AmbientScene.AURORA_WEATHER &&
            settings.ambientBackgroundMode != AmbientBackgroundMode.IMMICH_ALBUM

    /** Weather from the Home Assistant weather entity when one is set and HA is configured, else Open-Meteo. */
    private fun startScreensaverWeather(settings: KioskSettings) {
        screensaverWeatherJob?.cancel()
        val entity = settings.ambientWeatherEntity.trim()
        val homeAssistant = HomeAssistantClient(settings.homeAssistantUrl, prefs.homeAssistantToken())
        val useHomeAssistant = entity.isNotEmpty() && homeAssistant.isConfigured
        val location = settings.ambientWeatherLocation.trim()
        if (!useHomeAssistant && location.isBlank()) {
            binding.ambientScreensaver.showWeatherError(locationMissing = true)
            return
        }

        binding.ambientScreensaver.showWeatherLoading(if (useHomeAssistant) entity else location)
        screensaverWeatherJob = scope.launch {
            while (isActive && isAmbientDimmed) {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (useHomeAssistant) AmbientWeatherClient.fetchHomeAssistant(homeAssistant, entity)
                        else AmbientWeatherClient.fetch(location)
                    }
                }
                if (!isAmbientDimmed) break
                result.onSuccess(binding.ambientScreensaver::showWeather)
                    .onFailure { binding.ambientScreensaver.showWeatherError(locationMissing = false) }
                // A local station is cheap to ask and changes by the minute; Open-Meteo updates slowly.
                delay(if (useHomeAssistant) HA_WEATHER_REFRESH_MS else SCREENSAVER_WEATHER_REFRESH_MS)
            }
        }
    }

    private fun applyPresenceWakePolicy() {
        val settings = prefs.load()
        sensorManager.unregisterListener(this)
        proximityWakeGate.reset()
        if (settings.ambientModeEnabled && settings.presenceWakeEnabled) {
            sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let { sensor ->
                sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }

        val shouldRunCamera = settings.ambientModeEnabled && settings.presenceWakeEnabled
        if (!shouldRunCamera) {
            presenceWakePermissionAttempted = false
            presenceWakeRequested = false
            stopPresenceWakePipeline()
            return
        }
        presenceWakeRequested = true

        if (!hasAllPermissions(arrayOf(Manifest.permission.CAMERA))) {
            stopPresenceWakePipeline()
            if (!pendingPresenceWakePermissionRequest && !presenceWakePermissionAttempted) {
                presenceWakePermissionAttempted = true
                pendingPresenceWakePermissionRequest = true
                permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
            }
            return
        }

        presenceWakePermissionAttempted = false
        startPresenceWakePipeline()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_PROXIMITY) return
        val near = event.values.firstOrNull()?.let { it < event.sensor.maximumRange } ?: return
        if (!proximityWakeGate.update(near)) return

        onPresenceDetected()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun ensurePresenceWakeExecutor(): ExecutorService {
        val existing = presenceWakeExecutor
        if (existing != null && !existing.isShutdown) {
            return existing
        }
        return Executors.newSingleThreadExecutor().also { presenceWakeExecutor = it }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun startPresenceWakePipeline() {
        if (presenceWakeAnalysis != null || presenceWakeStartPending) {
            return
        }
        presenceWakeStartPending = true

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            presenceWakeStartPending = false
            if (!presenceWakeRequested) {
                return@addListener
            }
            val provider = runCatching { providerFuture.get() }.getOrElse { error ->
                prefs.recordLastLoadStatus("Presence wake start failed: ${error.message}")
                return@addListener
            }
            if (!prefs.load().presenceWakeEnabled || !prefs.load().ambientModeEnabled) {
                return@addListener
            }

            val selector = selectPresenceCamera(provider) ?: run {
                prefs.recordLastLoadStatus("Presence wake unavailable: no camera found")
                return@addListener
            }

            val analysisBuilder = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(160, 120),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                        .build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            Camera2Interop.Extender(analysisBuilder).setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(15, 15)
            )
            val analysis = analysisBuilder.build()

            analysis.setAnalyzer(ensurePresenceWakeExecutor()) { imageProxy ->
                analyzePresenceWakeFrame(imageProxy)
            }

            runCatching {
                provider.bindToLifecycle(this, selector, analysis)
            }.onSuccess {
                presenceWakeCameraProvider = provider
                presenceWakeAnalysis = analysis
                Log.i(TAG, "Motion wake camera started")
            }.onFailure { error ->
                analysis.clearAnalyzer()
                prefs.recordLastLoadStatus("Presence wake start failed: ${error.message}")
                Log.w(TAG, "Motion wake camera failed", error)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopPresenceWakePipeline() {
        presenceWakeAnalysis?.clearAnalyzer()
        presenceWakeAnalysis?.let { analysis ->
            runCatching { presenceWakeCameraProvider?.unbind(analysis) }
        }
        presenceWakeAnalysis = null
        presenceMotionDetector.reset()
        lastPresenceAnalysisAtMillis = 0L
    }

    private fun selectPresenceCamera(provider: ProcessCameraProvider): CameraSelector? {
        return when {
            runCatching { provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false) ->
                CameraSelector.DEFAULT_FRONT_CAMERA
            runCatching { provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false) ->
                CameraSelector.DEFAULT_BACK_CAMERA
            else -> null
        }
    }

    private fun maybePromptStartupCameraPermission() {
        val hasCameraPermission =
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        if (hasCameraPermission) {
            prefs.markStartupCameraPromptShown()
            return
        }
        if (!prefs.shouldShowStartupCameraPrompt()) {
            return
        }

        prefs.markStartupCameraPromptShown()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.startup_camera_prompt_title)
            .setMessage(R.string.startup_camera_prompt_message)
            .setNegativeButton(R.string.not_now, null)
            .setPositiveButton(R.string.allow_camera) { _, _ ->
                pendingStartupCameraPermissionRequest = true
                permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
            }
            .show()
    }

    private fun startLocalControlServer(port: Int) {
        val callbacks = object : LocalControlCallbacks {
            override fun status(): LocalControlStatus {
                val task = FutureTask { currentLocalControlStatus() }
                mainHandler.post(task)
                return try {
                    task.get(LOCAL_CONTROL_UI_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IllegalStateException("Status read interrupted", error)
                } catch (error: Exception) {
                    task.cancel(false)
                    throw IllegalStateException("Status read timed out", error)
                }
            }

            override fun capturePreview(): LocalControlPreviewResult = captureCurrentPreview()

            override fun reloadDashboard() {
                mainHandler.post { loadDashboard() }
            }

            override fun restartEngine() {
                mainHandler.post { recreateCurrentEngine() }
            }

            override fun openSettings() {
                mainHandler.post {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
            }

            override fun openUrl(url: String) {
                mainHandler.post {
                    openDashboardUrl(url)
                }
            }

            override fun showTakeover(url: String, seconds: Int) {
                mainHandler.post {
                    showEventTakeover(
                        WallModeMqttCommand.ShowTakeover(
                            id = "local-control",
                            url = url,
                            seconds = seconds,
                            priority = MqttContract.DEFAULT_TAKEOVER_PRIORITY
                        )
                    )
                }
            }

            override fun dismissTakeover() {
                mainHandler.post { dismissEventTakeover() }
            }

            override fun discoverHomeAssistantServers(): Result<List<HomeAssistantDiscoveryResult>> {
                return runCatching {
                    HomeAssistantDiscovery.discoverCandidates(this@MainActivity)
                }
            }

            override fun connectToHomeAssistantServer(baseUrl: String): Result<Unit> {
                return runLocalSettingsChange {
                    val updated = prefs.load().copy(
                        homeAssistantUrl = KioskPreferences.normalizeBaseUrl(baseUrl)
                    )
                    prefs.save(updated)
                    prefs.recordLastLoadStatus("Control discovery connected: ${updated.homeAssistantUrl}")
                    loadDashboard()
                }
            }

            override fun saveSettings(section: String, params: Map<String, String>): Result<String> {
                return runLocalSettingsChange {
                    val current = prefs.load()
                    if (params["_revision"] != LocalControlSettings.revision(section, current)) {
                        throw LocalControlSettingsException(
                            "These settings changed since this page was opened. Reload this page before saving."
                        )
                    }
                    val updated = try {
                        LocalControlSettings.apply(section, params, current)
                    } catch (error: IllegalArgumentException) {
                        throw LocalControlSettingsException(error.message ?: "Invalid settings")
                    }
                    val mqttPassword = if (section == "device") params["mqttPassword"].orEmpty() else ""
                    val clearPassword = section == "device" && params["clearMqttPassword"] == "on"
                    val haToken = if (section == "dashboard") params["haAccessToken"].orEmpty().trim() else ""
                    val clearHaToken = section == "dashboard" && params["clearHaAccessToken"] == "on"
                    if (haToken.isNotEmpty() && clearHaToken) {
                        throw LocalControlSettingsException("Choose either a new access token or Remove the saved token")
                    }
                    val cameraStream = if (section == "dashboard") params["cameraStream"].orEmpty().trim() else ""
                    val clearCameraStream = section == "dashboard" && params["clearCameraStream"] == "on"
                    if (cameraStream.isNotEmpty() && clearCameraStream) {
                        throw LocalControlSettingsException("Choose either a new camera stream or Remove the saved stream")
                    }
                    if (cameraStream.isNotEmpty() && !KioskPreferences.isValidCameraStream(cameraStream)) {
                        throw LocalControlSettingsException("Enter an rtsp:// or rtsps:// camera address")
                    }
                    if (mqttPassword.isNotEmpty() && clearPassword) {
                        throw LocalControlSettingsException("Choose either a new MQTT password or Clear password")
                    }
                    val keepPassword = !clearPassword && prefs.hasMqttPassword() &&
                        MqttContract.brokerIdentity(current.mqttBrokerHost, current.mqttBrokerPort,
                            current.mqttUseTls, current.mqttUsername) ==
                        MqttContract.brokerIdentity(updated.mqttBrokerHost, updated.mqttBrokerPort,
                            updated.mqttUseTls, updated.mqttUsername)
                    if (updated.mqttEnabled && updated.mqttUsername.isBlank() &&
                        (mqttPassword.isNotEmpty() || keepPassword)) {
                        throw LocalControlSettingsException("An MQTT password requires a username")
                    }
                    if (updated.localControlEnabled && updated.localControlPort != current.localControlPort) {
                        try {
                            java.net.ServerSocket().use { it.bind(java.net.InetSocketAddress(updated.localControlPort)) }
                        } catch (_: Exception) {
                            throw LocalControlSettingsException("That control panel port is unavailable; choose another port")
                        }
                    }
                    try {
                        prefs.save(updated)
                    } catch (error: IllegalArgumentException) {
                        throw LocalControlSettingsException(error.message ?: "Invalid settings")
                    }
                    if (clearPassword) prefs.clearMqttPassword()
                    if (mqttPassword.isNotEmpty()) prefs.setMqttPassword(mqttPassword)
                    if (clearHaToken) prefs.clearHomeAssistantToken()
                    if (haToken.isNotEmpty()) prefs.setHomeAssistantToken(haToken)
                    if (clearCameraStream) prefs.clearNativeCameraStream()
                    if (cameraStream.isNotEmpty()) prefs.setNativeCameraStream(cameraStream)

                    val saved = prefs.load()
                    activeSettings = saved
                    val wasAmbient = isAmbientDimmed
                    applyWindowSettings()
                    applySchedulers()
                    refreshMqttManager()
                    if (section == "dashboard" || section == "browser") loadDashboard()
                    if (wasAmbient && saved.ambientModeEnabled) {
                        ambientDimRunnable?.let(mainHandler::removeCallbacks)
                        enterAmbientMode(saved, saved.ambientScreensaverEnabled)
                    }
                    // Let the HTTP response arrive before closing its server or recreating the theme.
                    mainHandler.postDelayed({
                        if (!isDestroyed) {
                            refreshLocalControlServer()
                            prefs.applyThemeMode()
                            if (section == "system") maybeRunAutoUpdateCheck()
                        }
                    }, 750L)
                    when {
                        !saved.localControlEnabled ->
                            "Settings saved. The browser panel is now disabled; re-enable it on the tablet if needed."
                        saved.localControlPort != current.localControlPort ->
                            "Settings saved. Reconnect and sign in at ${LocalControlServer.discoverPrimaryUrl(saved.localControlPort)}"
                        saved.themeMode != current.themeMode ->
                            "Settings saved. The theme is updating; sign in again if the panel reconnects."
                        else -> "Settings saved and applied."
                    }
                }
            }
        }

        localControlServer = LocalControlServer(prefs, callbacks, port).also { server ->
            server.startSafely()
                .onSuccess {
                    localControlServerPort = server.activePort()
                    val localAddress = server.primaryLocalUrl()
                    prefs.recordLastLoadStatus("Local control: $localAddress")
                }
                .onFailure { error ->
                    prefs.recordLastLoadStatus("Local control start failed: ${error.message}")
                    Log.w(TAG, "Failed to start local control server", error)
                    localControlServer = null
                    localControlServerPort = -1
                }
        }
    }

    private fun <T> runLocalSettingsChange(change: () -> T): Result<T> {
        val task = FutureTask {
            runCatching {
                if (lifecycle.currentState != androidx.lifecycle.Lifecycle.State.RESUMED) {
                    throw LocalControlSettingsException("Close WallMode settings on the tablet, then save again")
                }
                if (activeEventTakeover != null) {
                    throw LocalControlSettingsException("Close the current event or camera view, then save again")
                }
                change()
            }
        }
        mainHandler.post(task)
        return try {
            task.get(LOCAL_CONTROL_UI_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (error: Exception) {
            task.cancel(false)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            Result.failure(LocalControlSettingsException("No save confirmation received. Reload this page before retrying."))
        }
    }

    private fun refreshLocalControlServer() {
        val settings = prefs.load()
        if (!settings.localControlEnabled) {
            stopLocalControlServer()
            return
        }

        val desiredPort = KioskPreferences.clampInt(
            settings.localControlPort,
            KioskPreferences.MIN_LOCAL_CONTROL_PORT,
            KioskPreferences.MAX_LOCAL_CONTROL_PORT
        )
        val shouldRestart = localControlServer == null || localControlServerPort != desiredPort
        if (!shouldRestart) {
            return
        }

        stopLocalControlServer()
        startLocalControlServer(desiredPort)
    }

    private fun stopLocalControlServer() {
        localControlServer?.stopSafely()
        localControlServer = null
        localControlServerPort = -1
    }

    private fun refreshMqttManager() {
        val settings = prefs.load()
        val storedPassword = prefs.mqttPassword()
        if (!settings.mqttEnabled) {
            mqttStateJob?.cancel()
            mqttStateJob = null
            mqttManager?.stop(removeDiscovery = true)
            mqttManager = null
            prefs.recordMqttState("disabled")
            return
        }
        if (!MqttContract.isValidBroker(settings.mqttBrokerHost, settings.mqttBrokerPort) ||
            (storedPassword.isNotEmpty() && settings.mqttUsername.isBlank())
        ) {
            mqttStateJob?.cancel()
            mqttStateJob = null
            mqttManager?.stop(removeDiscovery = true)
            mqttManager = null
            prefs.recordMqttState("configuration error")
            return
        }

        mqttManager?.takeIf { it.matches(settings, storedPassword) }?.let { existing ->
            existing.retryInitialConnection()
            publishMqttState()
            return
        }

        mqttManager?.stop(removeDiscovery = true)
        mqttManager = runCatching {
            MqttManager(
                deviceKey = prefs.mqttDeviceKey(),
                settings = settings,
                password = storedPassword,
                appVersion = currentVersionName(),
                onCommand = { command -> mainHandler.post { handleMqttCommand(command) } },
                onConnectionState = prefs::recordMqttState,
                onStateRequested = {
                    mainHandler.post {
                        publishMqttState()
                        lightRing?.requestState()
                    }
                },
                lightRing = lightRing != null
            )
        }.getOrElse {
            prefs.recordMqttState("configuration error")
            Log.w(TAG, "MQTT setup failed", it)
            null
        }
        mqttStateJob?.cancel()
        mqttStateJob = null
        mqttManager?.let { manager ->
            manager.start()
            publishMqttState()
            mqttStateJob = scope.launch {
                while (isActive) {
                    delay(MQTT_STATE_INTERVAL_MS)
                    publishMqttState()
                }
            }
        }
    }

    internal fun handleMqttCommand(command: WallModeMqttCommand) {
        if (activeEventTakeover?.camera != null &&
            (command is WallModeMqttCommand.OpenUrl || command is WallModeMqttCommand.SetDisplayMode)
        ) {
            publishMqttState() // the camera keeps the screen; put the control in Home Assistant back
            return
        }
        when (command) {
            WallModeMqttCommand.Reload -> reloadCurrentTarget()
            WallModeMqttCommand.RestartEngine -> recreateCurrentEngine()
            is WallModeMqttCommand.OpenUrl -> {
                leaveAmbientMode()
                openDashboardUrl(command.url)
                resetAmbientTimer()
            }
            is WallModeMqttCommand.ShowTakeover -> showEventTakeover(command)
            is WallModeMqttCommand.ShowActionCard -> showActionCard(command)
            is WallModeMqttCommand.ShowCamera -> showCameraTakeover(command)
            is WallModeMqttCommand.ShowBanner -> {
                bannerOverlay.show(command.notice, prefs.load().adminButtonCorner)
                // Short attention blink; priority 0 so Home Assistant LED alerts keep precedence.
                lightRing?.handle(
                    LightRingCommand.ShowAlert(
                        id = "banner",
                        layer = LightLayer(command.notice.level.ledColor, 255, LightEffect.BLINK),
                        priority = 0,
                        seconds = BANNER_LED_BLINK_SECONDS
                    )
                )
            }
            is WallModeMqttCommand.ClearBanner -> bannerOverlay.dismiss(command.id)
            is WallModeMqttCommand.Announce -> {
                announcementSpeaker.announce(command.text, command.volume)
            }
            WallModeMqttCommand.StopAnnouncement -> announcementSpeaker.stop()
            is WallModeMqttCommand.ClearTakeover -> dismissEventTakeover(command.id)
            is WallModeMqttCommand.LightRing -> lightRing?.handle(command.command)
            is WallModeMqttCommand.SetAmbientBrightness -> {
                val updated = prefs.load().copy(ambientBrightnessPercent = command.percent)
                prefs.save(updated)
                if (isAmbientDimmed) applyAmbientBrightness(updated)
                publishMqttState()
            }
            is WallModeMqttCommand.SetAmbientTimeout -> {
                prefs.save(prefs.load().copy(ambientDimAfterSeconds = command.seconds))
                resetAmbientTimer()
                publishMqttState()
            }
            is WallModeMqttCommand.SetAmbientScene -> {
                val updated = prefs.load().copy(ambientScene = command.scene)
                prefs.save(updated)
                binding.ambientScreensaver.scene = command.scene
                screensaverWeatherJob?.cancel()
                screensaverWeatherJob = null
                if (isAmbientDimmed &&
                    binding.ambientScreensaver.visibility == View.VISIBLE &&
                    wantsScreensaverWeather(updated)
                ) {
                    startScreensaverWeather(updated)
                }
                publishMqttState()
            }
            is WallModeMqttCommand.OpenProfile -> openDashboardProfile(command.profile)
            is WallModeMqttCommand.SetProfileSchedule -> {
                val settings = prefs.load()
                if (command.enabled && !DashboardProfileSchedule.hasValidStartHours(
                        settings.homeStartHour,
                        settings.wallStartHour,
                        settings.nightStartHour
                    )
                ) {
                    prefs.recordMqttState("profile schedule rejected: invalid start hours")
                    publishMqttState()
                    return
                }
                prefs.save(settings.copy(scheduleProfilesEnabled = command.enabled))
                scheduleProfileSwitching()
                if (command.enabled) {
                    if (activeEventTakeover == null) loadDashboard() else pendingScheduledProfile = true
                } else {
                    publishMqttState()
                }
            }
            is WallModeMqttCommand.SetBrowserEngine -> {
                val current = prefs.load()
                if (current.browserEngine != command.engine) {
                    prefs.save(current.copy(browserEngine = command.engine))
                    recreateCurrentEngine()
                } else {
                    publishMqttState()
                }
            }
            is WallModeMqttCommand.SetDisplayMode -> {
                dismissEventTakeover(restoreDisplayMode = false)
                ambientDimRunnable?.let(mainHandler::removeCallbacks)
                ambientDimRunnable = null
                leaveAmbientMode()
                val settings = prefs.load()
                when (command.mode) {
                    MqttContract.DISPLAY_DIM -> enterAmbientMode(settings, showScreensaver = false)
                    MqttContract.DISPLAY_SCREENSAVER -> enterAmbientMode(settings, showScreensaver = true)
                    else -> resetAmbientTimer()
                }
                publishMqttState()
            }
        }
    }

    private fun publishMqttState() {
        val manager = mqttManager ?: return
        val settings = prefs.load()
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPercent = if (level >= 0 && scale > 0) {
            (level * 100 / scale).coerceIn(0, 100)
        } else {
            0
        }
        val batteryStatus = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = batteryStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
            batteryStatus == BatteryManager.BATTERY_STATUS_FULL
        val networkConnected = connectivityManager.activeNetwork?.let { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } == true
        val screenOn = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        val displayMode = currentDisplayMode()
        val takeover = activeEventTakeover
        val dashboardProblem = mainFrameLoadState.hasProblem ||
            binding.recoveryOverlay.visibility == View.VISIBLE
        val health = when {
            !networkConnected -> "offline"
            dashboardProblem -> "recovering"
            else -> "ok"
        }
        manager.publishState(
            WallModeMqttState(
                batteryPercent = batteryPercent,
                charging = charging,
                screenOn = screenOn,
                screensaverActive = displayMode == MqttContract.DISPLAY_SCREENSAVER,
                dashboardProblem = dashboardProblem,
                currentPage = binding.webView.url ?: loadedDashboardUrl,
                health = health,
                webViewVersion = webViewVersionName(),
                appVersion = currentVersionName(),
                ambientBrightness = settings.ambientBrightnessPercent,
                ambientTimeout = settings.ambientDimAfterSeconds,
                ambientScene = MqttContract.ambientSceneName(settings.ambientScene),
                activeProfile = MqttContract.profileName(activeDashboardProfile),
                profileScheduleEnabled = settings.scheduleProfilesEnabled,
                browserEngine = if (settings.browserEngine == BrowserEngine.WEBVIEW) {
                    MqttContract.ENGINE_WEBVIEW
                } else {
                    MqttContract.ENGINE_CHROMIUM
                },
                displayMode = displayMode,
                networkConnected = networkConnected,
                takeoverActive = takeover != null,
                takeoverId = takeover?.id.orEmpty(),
                takeoverPriority = takeover?.priority ?: 0
            )
        )
    }

    private fun currentDisplayMode(): String {
        return when {
            !isAmbientDimmed -> MqttContract.DISPLAY_DASHBOARD
            binding.ambientScreensaver.visibility == View.VISIBLE -> MqttContract.DISPLAY_SCREENSAVER
            else -> MqttContract.DISPLAY_DIM
        }
    }

    private fun reloadCurrentTarget() {
        val takeover = activeEventTakeover
        if (takeover == null) {
            loadDashboard()
        } else if (takeover.actionCard != null) {
            showActionCardUi(takeover.actionCard)
        } else if (takeover.camera == null) { // a camera view reconnects by itself: reloading would only blank it
            loadWebUrl(takeover.url ?: return, prefs.load(), rememberAsDashboard = false)
        }
    }

    private fun openDashboardProfile(profile: DashboardProfile) {
        if (activeEventTakeover != null) return
        val settings = prefs.load()
        val path = DashboardProfileSchedule.path(profile, settings)
        openDashboardUrl(prefs.buildDashboardUrl(settings, path), settings, profile)
    }

    private fun showEventTakeover(command: WallModeMqttCommand.ShowTakeover) {
        if (!replaceTakeover(command.id, command.priority, command.seconds, url = command.url)) return
        loadWebUrl(command.url, prefs.load(), rememberAsDashboard = false)
        scheduleEventTakeoverTimeout(activeEventTakeover!!)
        publishMqttState()
    }

    private fun showActionCard(command: WallModeMqttCommand.ShowActionCard) {
        if (!replaceTakeover(command.id, command.priority, command.seconds, actionCard = command)) return
        showActionCardUi(command)
        scheduleEventTakeoverTimeout(activeEventTakeover!!)
        publishMqttState()
    }

    private fun showCameraTakeover(command: WallModeMqttCommand.ShowCamera) {
        val shown = activeEventTakeover?.camera
        val samePicture = shown != null && shown.stream == command.stream &&
            (command.stream != null || shown.entityId == command.entityId)
        if (samePicture && shown?.id == DASHBOARD_CAMERA_ID && command.id != DASHBOARD_CAMERA_ID) {
            if (command.priority < activeEventTakeover!!.priority) return
            // Someone is already watching this camera: announce the event, but do not give the picture an end.
            if (command.chime) playDoorbellChime(this)
            pulseRing(command)
            return
        }
        if (!replaceTakeover(command.id, command.priority, command.seconds, camera = command)) return
        if (command.chime) playDoorbellChime(this)
        // The same picture again (a second ring, a person who then rings) keeps playing.
        showCameraUi(command, restart = !samePicture)
        scheduleEventTakeoverTimeout(activeEventTakeover!!)
        publishMqttState()
    }

    /** Shows a camera picked in the camera menu until a tap; an event's camera only interrupts it. */
    private fun showMenuCamera(camera: MenuCamera) {
        // Someone at the screen chose this one, so it also replaces a doorbell that is showing.
        activeEventTakeover = activeEventTakeover?.let {
            if (it.camera != null) it.copy(priority = MqttContract.MIN_TAKEOVER_PRIORITY) else it
        }
        showCameraTakeover(
            WallModeMqttCommand.ShowCamera(DASHBOARD_CAMERA_ID, camera.entity.takeIf { camera.stream.isEmpty() },
                camera.stream.ifEmpty { null }, MqttContract.DEFAULT_TAKEOVER_SECONDS, MqttContract.DEFAULT_TAKEOVER_PRIORITY)
        )
    }

    /**
     * Makes this the active takeover unless a different, higher-priority one is showing, or a camera: that
     * gives way only to another camera, because the live picture must never drop off the screen. Keeps the
     * first takeover's return point, so a chain of events still restores the original page and mode.
     * Exactly one of [url], [actionCard] or [camera] is set; only a URL replaces the web content.
     */
    private fun replaceTakeover(
        id: String,
        priority: Int,
        seconds: Int,
        url: String? = null,
        actionCard: WallModeMqttCommand.ShowActionCard? = null,
        camera: WallModeMqttCommand.ShowCamera? = null
    ): Boolean {
        val current = activeEventTakeover
        if (current != null && current.id != id && priority < current.priority) return false
        if (current?.camera != null && camera == null) return false

        val returnUrl = current?.returnUrl
            ?: binding.webView.url?.takeIf(KioskPreferences::isHttpOrHttpsUrl)
            ?: loadedDashboardUrl.takeIf(KioskPreferences::isHttpOrHttpsUrl)
            ?: prefs.buildDashboardUrl(prefs.load())
        val returnMode = current?.returnDisplayMode ?: currentDisplayMode()
        activeEventTakeover = ActiveEventTakeover(
            id = id,
            url = url,
            actionCard = actionCard,
            camera = camera,
            priority = if (current?.id == id) maxOf(current.priority, priority) else priority,
            returnUrl = returnUrl,
            returnDisplayMode = returnMode,
            expiresAtElapsedRealtime = SystemClock.elapsedRealtime() + seconds * 1_000L,
            webContentReplaced = url != null || current?.webContentReplaced == true,
            resumeCamera = if (id == DASHBOARD_CAMERA_ID) null
                else current?.camera?.takeIf { it.id == DASHBOARD_CAMERA_ID } ?: current?.resumeCamera
        )
        eventTakeoverTimeout?.let(mainHandler::removeCallbacks)
        ambientDimRunnable?.let(mainHandler::removeCallbacks)
        ambientDimRunnable = null
        leaveAmbientMode()
        if (actionCard == null) hideActionCardUi()
        if (camera == null) hideCameraUi()
        return true
    }

    private fun showActionCardUi(card: WallModeMqttCommand.ShowActionCard) {
        binding.actionCardTitle.text = card.title
        binding.actionCardMessage.apply {
            text = card.message
            visibility = if (card.message.isBlank()) View.GONE else View.VISIBLE
        }
        binding.actionCardError.visibility = View.GONE
        val buttons = listOf<MaterialButton>(
            binding.actionCardButton1,
            binding.actionCardButton2,
            binding.actionCardButton3
        )
        buttons.forEachIndexed { index, button ->
            val action = card.actions.getOrNull(index)
            button.visibility = if (action == null) View.GONE else View.VISIBLE
            button.isEnabled = true
            button.text = action?.label.orEmpty()
            button.setOnClickListener(
                action?.let { selected ->
                    View.OnClickListener { sendActionCardResponse(card.id, selected.id, buttons) }
                }
            )
        }
        binding.actionCardOverlay.visibility = View.VISIBLE
        binding.adminTapZone.bringToFront()
    }

    private fun sendActionCardResponse(
        cardId: String,
        actionId: String,
        buttons: List<MaterialButton>
    ) {
        buttons.forEach { it.isEnabled = false }
        if (mqttManager?.publishActionResponse(cardId, actionId) == true) {
            dismissEventTakeover(cardId)
        } else {
            binding.actionCardError.visibility = View.VISIBLE
            buttons.filter { it.visibility == View.VISIBLE }.forEach { it.isEnabled = true }
        }
    }

    private fun hideActionCardUi() {
        binding.actionCardOverlay.visibility = View.GONE
    }

    private fun showCameraUi(camera: WallModeMqttCommand.ShowCamera, restart: Boolean = true) {
        cameraMenu.close()
        binding.cameraTakeover.setOnClickListener { dismissEventTakeover(camera.id) }
        binding.cameraTakeover.visibility = View.VISIBLE
        binding.ambientScreensaver.stopSlideshowVideo() // silence it and free its decoder too
        updateDashboardCamera() // free the decoder before this stream starts
        if (restart) startCameraPicture(camera)
        binding.adminTapZone.bringToFront()
        // Someone opened it on the screen: no need to draw attention, nor for a doorbell it replaced.
        if (camera.id == DASHBOARD_CAMERA_ID) {
            lightRing?.handle(LightRingCommand.ClearAlert(CAMERA_LED_ALERT_ID))
            return
        }
        pulseRing(camera)
    }

    /** Calm pulse for the event's ttl; hideCameraUi clears it earlier when the camera closes. */
    private fun pulseRing(camera: WallModeMqttCommand.ShowCamera) {
        lightRing?.handle(
            LightRingCommand.ShowAlert(
                id = CAMERA_LED_ALERT_ID,
                layer = LightLayer(CAMERA_LED_COLOR, 255, LightEffect.PULSE),
                priority = camera.priority,
                seconds = camera.seconds
            )
        )
    }

    private fun startCameraPicture(camera: WallModeMqttCommand.ShowCamera) {
        val view = binding.cameraTakeover
        fun snapshots(entityId: String) =
            view.start(HomeAssistantClient(prefs.load().homeAssistantUrl, prefs.homeAssistantToken()), entityId)
        val hls = camera.stream != null && !MqttContract.isRtspUrl(camera.stream)
        // Home Assistant's HLS address dies with its stream, so retrying it could fail forever.
        view.onStreamError = camera.entityId?.takeIf { hls }?.let { entityId -> { snapshots(entityId) } }
        if (camera.stream != null) view.play(camera.stream) else camera.entityId?.let(::snapshots)
    }

    private fun hideCameraUi() {
        if (binding.cameraTakeover.visibility != View.VISIBLE) return
        binding.cameraTakeover.stop()
        binding.cameraTakeover.visibility = View.GONE
        lightRing?.handle(LightRingCommand.ClearAlert(CAMERA_LED_ALERT_ID))
        updateDashboardCamera()
    }

    private fun restoreEventTakeover(state: Bundle?) {
        if (state == null) return
        activeDashboardProfile = DashboardProfile.entries.firstOrNull {
            it.name == state.getString(STATE_ACTIVE_PROFILE)
        }
        pendingScheduledProfile = state.getBoolean(STATE_PENDING_SCHEDULED_PROFILE, false)
        val id = state.getString(STATE_TAKEOVER_ID).orEmpty()
        val url = state.getString(STATE_TAKEOVER_URL).orEmpty()
        val actionCard = state.getString(STATE_TAKEOVER_CARD)?.let { payload ->
            MqttContract.parseCommand("takeover", payload, retained = false)
                as? WallModeMqttCommand.ShowActionCard
        }
        val priority = state.getInt(STATE_TAKEOVER_PRIORITY)
        val camera = MqttContract.validatedCameraTakeover(
            id,
            state.getString(STATE_TAKEOVER_CAMERA),
            state.getString(STATE_TAKEOVER_STREAM)?.takeIf(MqttContract::isRtspUrl), // else its snapshots
            seconds = null,
            priority = priority
        )
        val returnUrl = state.getString(STATE_TAKEOVER_RETURN_URL).orEmpty()
        val returnMode = state.getString(STATE_TAKEOVER_RETURN_MODE).orEmpty()
        val expiresAt = state.getLong(STATE_TAKEOVER_EXPIRES_AT)
        if (id.isBlank() ||
            (actionCard != null && actionCard.id != id) ||
            (actionCard == null && camera == null && !KioskPreferences.isHttpOrHttpsUrl(url)) ||
            !KioskPreferences.isHttpOrHttpsUrl(returnUrl) ||
            (camera == null && expiresAt <= SystemClock.elapsedRealtime())
        ) return
        activeEventTakeover = ActiveEventTakeover(
            id = id,
            url = url.takeIf { actionCard == null && camera == null },
            actionCard = actionCard,
            camera = camera,
            priority = priority,
            returnUrl = returnUrl,
            returnDisplayMode = returnMode,
            expiresAtElapsedRealtime = expiresAt,
            webContentReplaced = true, // a new activity has no page yet
            resumeCamera = MqttContract.validatedCameraTakeover(
                DASHBOARD_CAMERA_ID,
                state.getString(STATE_TAKEOVER_RESUME_CAMERA),
                state.getString(STATE_TAKEOVER_RESUME_STREAM)?.takeIf(MqttContract::isRtspUrl),
                seconds = null,
                priority = null
            )
        )
    }

    private fun resumeEventTakeover(): Boolean {
        val takeover = activeEventTakeover ?: return false
        takeover.actionCard?.let(::showActionCardUi)
            ?: takeover.camera?.let(::showCameraUi)
            ?: loadWebUrl(takeover.url ?: return false, prefs.load(), rememberAsDashboard = false)
        scheduleEventTakeoverTimeout(takeover)
        return true
    }

    private fun scheduleEventTakeoverTimeout(takeover: ActiveEventTakeover) {
        eventTakeoverTimeout?.let(mainHandler::removeCallbacks)
        if (takeover.camera?.id == DASHBOARD_CAMERA_ID) return // opened on the screen: stays until someone closes it
        val remaining = takeover.expiresAtElapsedRealtime - SystemClock.elapsedRealtime()
        if (remaining <= 0L) {
            dismissEventTakeover(takeover.id)
            return
        }
        eventTakeoverTimeout = Runnable { dismissEventTakeover(takeover.id) }
            .also { mainHandler.postDelayed(it, remaining) }
    }

    private fun dismissEventTakeover(id: String? = null, restoreDisplayMode: Boolean = true) {
        val takeover = activeEventTakeover ?: return
        if (id != null && takeover.id != id) return
        takeover.resumeCamera?.let { camera ->
            activeEventTakeover = takeover.copy(priority = MqttContract.MIN_TAKEOVER_PRIORITY)
            showCameraTakeover(camera)
            return
        }
        cancelEventTakeover()
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = null
        if (pendingScheduledProfile) {
            pendingScheduledProfile = false
            loadDashboard()
        } else if (takeover.webContentReplaced) {
            loadWebUrl(takeover.returnUrl, prefs.load(), rememberAsDashboard = true)
        }
        if (restoreDisplayMode) {
            when (takeover.returnDisplayMode) {
                MqttContract.DISPLAY_DIM -> enterAmbientMode(prefs.load(), showScreensaver = false)
                MqttContract.DISPLAY_SCREENSAVER -> enterAmbientMode(prefs.load(), showScreensaver = true)
                else -> resetAmbientTimer()
            }
        }
        publishMqttState()
    }

    private fun cancelEventTakeover(): Boolean {
        val hadTakeover = activeEventTakeover != null
        eventTakeoverTimeout?.let(mainHandler::removeCallbacks)
        eventTakeoverTimeout = null
        activeEventTakeover = null
        hideActionCardUi()
        hideCameraUi()
        return hadTakeover
    }

    private fun actionCardPayload(card: WallModeMqttCommand.ShowActionCard): String {
        return JSONObject().apply {
            put("action", "show")
            put("kind", "card")
            put("id", card.id)
            put("title", card.title)
            put("message", card.message)
            put("priority", card.priority)
            put("actions", JSONArray().apply {
                card.actions.forEach { action ->
                    put(JSONObject().put("id", action.id).put("label", action.label))
                }
            })
        }.toString()
    }

    private fun analyzePresenceWakeFrame(imageProxy: ImageProxy) {
        val settings = prefs.load()
        if (!settings.presenceWakeEnabled || !settings.ambientModeEnabled) {
            imageProxy.close()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastPresenceAnalysisAtMillis < PRESENCE_ANALYSIS_INTERVAL_MS) {
            imageProxy.close()
            return
        }
        lastPresenceAnalysisAtMillis = now

        val luminance = imageProxy.planes.firstOrNull()
        if (luminance == null) {
            imageProxy.close()
            return
        }

        val motionDetected = presenceMotionDetector.detect(
            luminance.buffer,
            imageProxy.width,
            imageProxy.height,
            luminance.rowStride,
            luminance.pixelStride
        )
        imageProxy.close()
        if (motionDetected) {
            onPresenceDetected()
        }
    }

    internal fun onPresenceDetected() {
        mainHandler.post {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@post
            val settings = prefs.load()
            if (!settings.presenceWakeEnabled || !settings.ambientModeEnabled) return@post
            mqttManager?.publishMotion()

            // Cooldown limits waking, never activity that postpones the idle deadline.
            if (isAmbientDimmed) {
                val now = SystemClock.elapsedRealtime()
                val lastWake = lastPresenceWakeAtMillis
                if (lastWake != null && now - lastWake < settings.presenceWakeCooldownSeconds * 1_000L) {
                    return@post
                }
                lastPresenceWakeAtMillis = now
                Log.i(TAG, "Motion detected; leaving ambient mode")
            }
            resetAmbientTimer()
        }
    }

    private fun setWindowBrightness(value: Float) {
        val params = window.attributes
        params.screenBrightness = value
        window.attributes = params
    }

    private fun applyAmbientBrightness(settings: KioskSettings = prefs.load()) {
        setWindowBrightness(
            if (settings.ambientFollowSystemBrightness) {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            } else {
                settings.ambientBrightnessPercent / 100f
            }
        )
    }

    private fun currentLocalControlStatus(): LocalControlStatus {
        val settings = prefs.load()
        val diagnostics = prefs.diagnosticsSnapshot()
        val dashboard = loadedDashboardUrl.ifBlank { prefs.buildDashboardUrl(settings) }
        val takeover = activeEventTakeover
        val currentPage = binding.webView.url ?: takeover?.url ?: dashboard
        val networkConnected = connectivityManager.activeNetwork?.let { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } == true
        val dashboardProblem = mainFrameLoadState.hasProblem ||
            binding.recoveryOverlay.visibility == View.VISIBLE
        val health = when {
            !networkConnected -> "offline"
            dashboardProblem -> "recovering"
            else -> "ok"
        }
        return LocalControlStatus(
            appVersion = currentVersionName(),
            engine = (currentEngine ?: settings.browserEngine).name,
            dashboardUrl = dashboard,
            homeAssistantUrl = settings.homeAssistantUrl,
            dashboardPath = settings.dashboardPath,
            appendKiosk = settings.appendKiosk,
            reloadIntervalSeconds = settings.reloadIntervalSeconds,
            autoReloadOnFailure = settings.autoReloadOnFailure,
            fullscreen = settings.fullscreen,
            keepScreenOn = settings.keepScreenOn,
            mqttEnabled = settings.mqttEnabled,
            takeoverActive = takeover != null,
            diagnostics = diagnostics,
            health = health,
            displayMode = if (takeover != null) "Temporary view" else currentDisplayMode(),
            currentPage = currentPage,
            lastError = when (health) {
                "offline" -> diagnostics.lastNetworkState
                "recovering" -> diagnostics.lastLoadStatus
                else -> "-"
            }
        )
    }

    private fun captureCurrentPreview(): LocalControlPreviewResult {
        val capture = SettableFuture.create<Bitmap?>()
        mainHandler.post {
            val bitmap = runCatching {
                val source = binding.root
                if (isDestroyed || !hasWindowFocus() || !source.isAttachedToWindow ||
                    source.width <= 0 || source.height <= 0
                ) {
                    null
                } else {
                    val scale = minOf(
                        1f,
                        PREVIEW_MAX_DIMENSION_PX.toFloat() / maxOf(source.width, source.height)
                    )
                    Bitmap.createBitmap(
                        maxOf(1, (source.width * scale).toInt()),
                        maxOf(1, (source.height * scale).toInt()),
                        Bitmap.Config.RGB_565
                    ).also { preview ->
                        Canvas(preview).apply {
                            scale(scale, scale)
                            source.draw(this)
                            if (binding.ambientScreensaver.visibility == View.VISIBLE) {
                                binding.ambientScreensaver.drawPreview(this)
                            }
                        }
                    }
                }
            }.getOrNull()
            if (!capture.set(bitmap)) {
                bitmap?.recycle()
            }
        }
        val bitmap = try {
            capture.get(PREVIEW_CAPTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            capture.set(null)
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            capture.set(null)
            null
        } ?: return LocalControlPreviewResult.Unavailable("WallMode is not visible")

        return try {
            val bytes = ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, output)) {
                    return LocalControlPreviewResult.Unavailable("Preview encoding failed")
                }
                output.toByteArray()
            }
            LocalControlPreviewResult.Jpeg(bytes)
        } finally {
            bitmap.recycle()
        }
    }

    private fun webViewVersionName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return WebView.getCurrentWebViewPackage()?.versionName ?: "unknown"
        }
        // API 23-25 has no provider lookup; check the two stock WebView provider packages.
        return listOf("com.google.android.webview", "com.android.webview").firstNotNullOfOrNull { pkg ->
            runCatching { packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull()
        } ?: "unknown"
    }

    private fun registerNetworkMonitoring() {
        if (networkCallbackRegistered) {
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                connectivityManager.registerDefaultNetworkCallback(networkCallback)
            } else {
                // API 23: no default-network callback; frames have one Wi-Fi network, so any
                // Internet-capable network is equivalent.
                connectivityManager.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    networkCallback
                )
            }
            networkCallbackRegistered = true
            prefs.recordNetworkState("registered")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback", e)
            prefs.recordNetworkState("register_failed")
        }
    }

    private fun unregisterNetworkMonitoring() {
        if (!networkCallbackRegistered) {
            return
        }
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
            // Callback may already be unregistered.
        } finally {
            networkCallbackRegistered = false
        }
    }

    private fun scheduleRetry(reason: String) {
        val settings = prefs.load()
        if (!settings.autoReloadOnFailure) {
            prefs.recordLastLoadStatus("Auto-reload disabled ($reason)")
            showRecoveryOverlay(
                getString(R.string.recovery_auto_reload_disabled),
                getString(R.string.recovery_open_settings_hint)
            )
            return
        }

        val delayMs = settings.reloadIntervalSeconds * 1_000L
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = Runnable { reloadCurrentTarget() }
        mainHandler.postDelayed(pendingRetry!!, delayMs)
        prefs.recordLastLoadStatus("Reload in ${settings.reloadIntervalSeconds}s ($reason)")

        showRecoveryOverlay(
            getString(R.string.recovery_retry_scheduled),
            getString(R.string.recovery_retry_details, settings.reloadIntervalSeconds)
        )

        Log.w(TAG, "Scheduled reload in ${settings.reloadIntervalSeconds}s. Reason: $reason")
    }

    private fun beginMainFrameLoad(url: String?) {
        val attempt = mainFrameLoadState.begin(url)
        cancelMainFrameLoadTimeout()
        binding.dashboardFallbackMessage.setText(R.string.dashboard_loading)
        binding.dashboardFallback.visibility = View.VISIBLE
        binding.recoveryOverlay.visibility = View.GONE
        mainFrameLoadTimeout = Runnable {
            if (!mainFrameLoadState.markFailed(attempt)) return@Runnable
            binding.webView.stopLoading()
            showMainFrameFailure("WebView load timeout")
        }.also { mainHandler.postDelayed(it, MAIN_FRAME_LOAD_TIMEOUT_MS) }
    }

    private fun handleMainFrameFailure(
        reason: String,
        url: String? = null,
        force: Boolean = false
    ) {
        val marked = when {
            force -> mainFrameLoadState.forceFailed()
            url != null -> mainFrameLoadState.markFailed(url)
            else -> mainFrameLoadState.markFailed()
        }
        if (!marked) return
        cancelMainFrameLoadTimeout()
        showMainFrameFailure(reason)
    }

    private fun showMainFrameFailure(reason: String) {
        binding.dashboardFallbackMessage.setText(R.string.dashboard_unavailable)
        binding.dashboardFallback.visibility = View.VISIBLE
        prefs.recordLastLoadStatus(reason)
        scheduleRetry(reason)
        publishMqttState()
    }

    private fun cancelMainFrameLoadTimeout() {
        mainFrameLoadTimeout?.let(mainHandler::removeCallbacks)
        mainFrameLoadTimeout = null
    }

    private fun showRecoveryOverlay(title: String, details: String) {
        binding.recoveryOverlay.visibility = View.VISIBLE
        binding.recoveryMessage.text = title
        binding.recoveryDetails.text = details
    }

    private fun exitKioskNow() {
        attemptStopLockTaskIfRunning()
        finishAndRemoveTask()
    }

    private fun maybeRunAutoUpdateCheck() {
        val settings = prefs.load()
        if (!settings.updatesEnabled || updateCheckInProgress || !KioskPreferences.isValidRepoSlug(settings.updatesRepo)) {
            return
        }

        val now = System.currentTimeMillis()
        val rawPrefs = getSharedPreferences(RAW_PREFS_NAME, MODE_PRIVATE)
        val lastCheck = rawPrefs.getLong(KEY_LAST_UPDATE_CHECK_AT, 0L)
        val cooldown = settings.updateCheckIntervalHours * 3_600_000L
        if (now - lastCheck < cooldown) {
            return
        }

        updateCheckInProgress = true
        rawPrefs.edit().putLong(KEY_LAST_UPDATE_CHECK_AT, now).apply()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                UpdateManager.fetchLatestRelease(settings.updatesRepo)
            }
            updateCheckInProgress = false

            result.onSuccess { release ->
                val currentLabel = UpdateManager.normalizedVersionLabel(currentVersionName())
                val latestLabel = UpdateManager.normalizedVersionLabel(release.tagName)
                val hasUpdate = UpdateManager.isNewerRelease(currentVersionName(), release.tagName)
                prefs.recordUpdateState(
                    if (hasUpdate) {
                        "update $latestLabel available (installed $currentLabel)"
                    } else {
                        "installed $currentLabel is up-to-date (latest $latestLabel)"
                    }
                )
                if (hasUpdate) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_available_toast, latestLabel),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }.onFailure { error ->
                prefs.recordUpdateState("update check failed: ${error.message}")
            }
        }
    }

    companion object {
        private const val TAG = "WallModeMain"
        private const val BANNER_LED_BLINK_SECONDS = 3
        private const val ADMIN_GESTURE_TAP_COUNT = 5
        private const val ADMIN_GESTURE_WINDOW_MS = 2_500L
        private const val IMMICH_RETRY_DELAY_MS = 30_000L
        private const val IMMICH_THUMBNAIL_RETRY_DELAY_MS = 5_000L
        private const val SLIDESHOW_VIDEO_MAX_MS = 10 * 60_000L
        private const val QUICK_RELOAD_DELAY_MS = 1_200L
        private const val SCREENSAVER_WEATHER_REFRESH_MS = 30 * 60_000L
        private const val HA_WEATHER_REFRESH_MS = 5 * 60_000L
        private const val SLIDESHOW_SWIPE_DP = 60
        private const val EDGE_SWIPE_START_DP = 32
        private const val QUICK_PANEL_OPEN_DP = 48
        private const val CAMERA_MENU_OPEN_DP = 16
        private const val MQTT_STATE_INTERVAL_MS = 60_000L
        private const val MAIN_FRAME_LOAD_TIMEOUT_MS = 30_000L
        private const val PRESENCE_ANALYSIS_INTERVAL_MS = 250L
        private const val PREVIEW_MAX_DIMENSION_PX = 720
        private const val PREVIEW_CAPTURE_TIMEOUT_SECONDS = 3L
        private const val PREVIEW_JPEG_QUALITY = 65
        private const val LOCAL_CONTROL_UI_TIMEOUT_SECONDS = 3L
        private const val CHROMIUM_FALLBACK_UA =
            "Mozilla/5.0 (Linux; Android 15; Tablet) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        private const val RAW_PREFS_NAME = "wallmode_prefs"
        private const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"
        private const val STATE_TAKEOVER_ID = "takeover_id"
        private const val STATE_TAKEOVER_URL = "takeover_url"
        private const val STATE_TAKEOVER_CARD = "takeover_card"
        private const val STATE_TAKEOVER_CAMERA = "takeover_camera"
        private const val STATE_TAKEOVER_STREAM = "takeover_stream"
        private const val CAMERA_LED_ALERT_ID = "takeover-camera"
        private const val DASHBOARD_CAMERA_ID = "dashboard-camera"
        private const val CAMERA_LED_COLOR = 0xFFFFFF
        private const val STATE_TAKEOVER_PRIORITY = "takeover_priority"
        private const val STATE_TAKEOVER_RETURN_URL = "takeover_return_url"
        private const val STATE_TAKEOVER_RETURN_MODE = "takeover_return_mode"
        private const val STATE_TAKEOVER_EXPIRES_AT = "takeover_expires_at"
        private const val STATE_TAKEOVER_RESUME_CAMERA = "takeover_resume_camera"
        private const val STATE_TAKEOVER_RESUME_STREAM = "takeover_resume_stream"
        private const val STATE_ACTIVE_PROFILE = "active_profile"
        private const val STATE_PENDING_SCHEDULED_PROFILE = "pending_scheduled_profile"
        private const val STATE_PRESENCE_PERMISSION_ATTEMPTED = "presence_permission_attempted"
    }

    private fun currentVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
        }.getOrDefault("0.0.0")
    }
}

internal class MotionWakeDetector {
    private var reference: IntArray? = null
    private var warmupFrames = 0
    private var motionFrames = 0

    @Synchronized
    fun reset() {
        reference = null
        warmupFrames = 0
        motionFrames = 0
    }

    @Synchronized
    fun detect(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): Boolean {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return false

        val current = IntArray(SAMPLE_COLUMNS * SAMPLE_ROWS)
        var sampleIndex = 0
        for (row in 0 until SAMPLE_ROWS) {
            val y = ((row + 0.5) * height / SAMPLE_ROWS).toInt().coerceAtMost(height - 1)
            for (column in 0 until SAMPLE_COLUMNS) {
                val x = ((column + 0.5) * width / SAMPLE_COLUMNS).toInt().coerceAtMost(width - 1)
                val bufferIndex = y * rowStride + x * pixelStride
                if (bufferIndex >= buffer.limit()) {
                    reset()
                    return false
                }
                current[sampleIndex++] = buffer.get(bufferIndex).toInt() and 0xff
            }
        }

        if (warmupFrames < WARMUP_FRAME_COUNT) {
            reference = current
            warmupFrames += 1
            motionFrames = 0
            return false
        }
        val previous = reference ?: return false

        val averageBrightnessChange = current.indices
            .sumOf { current[it] - previous[it] }
            .toDouble() / current.size
        val changedSamples = current.indices.count {
            kotlin.math.abs((current[it] - previous[it]) - averageBrightnessChange) >= PIXEL_DELTA
        }
        val motion = changedSamples >= current.size * MIN_CHANGED_RATIO

        if (!motion) {
            reference = current
            motionFrames = 0
            return false
        }

        motionFrames += 1
        if (motionFrames < REQUIRED_MOTION_FRAMES) return false

        reference = current
        motionFrames = 0
        return true
    }

    private companion object {
        const val SAMPLE_COLUMNS = 32
        const val SAMPLE_ROWS = 24
        const val PIXEL_DELTA = 16
        const val MIN_CHANGED_RATIO = 0.08
        const val REQUIRED_MOTION_FRAMES = 2
        const val WARMUP_FRAME_COUNT = 8
    }
}

internal class ProximityWakeGate {
    private var farSeen = false

    fun reset() {
        farSeen = false
    }

    fun update(near: Boolean): Boolean {
        if (!near) {
            farSeen = true
            return false
        }
        if (!farSeen) return false
        farSeen = false
        return true
    }
}

internal class MainFrameLoadState {
    private enum class Phase { IDLE, LOADING, VISIBLE, FAILED }

    private var phase = Phase.IDLE
    private var attempt = 0
    private var currentUrl: String? = null

    val isVisible: Boolean get() = phase == Phase.VISIBLE
    val isLoading: Boolean get() = phase == Phase.LOADING
    val hasProblem: Boolean get() = phase != Phase.VISIBLE

    fun begin(url: String? = null): Int {
        attempt += 1
        phase = Phase.LOADING
        currentUrl = url
        return attempt
    }

    fun updateCurrentUrl(url: String?) {
        if (phase == Phase.LOADING && !url.isNullOrBlank()) currentUrl = url
    }

    fun isCurrentUrl(url: String?): Boolean {
        return currentUrl == null || mainFrameCallbackMatches(url, currentUrl)
    }

    fun markVisible(url: String? = currentUrl): Boolean {
        if (phase != Phase.LOADING || !isCurrentUrl(url)) return false
        phase = Phase.VISIBLE
        return true
    }

    fun markFailed(expectedAttempt: Int = attempt): Boolean {
        if (phase != Phase.LOADING || expectedAttempt != attempt) return false
        phase = Phase.FAILED
        return true
    }

    fun markFailed(url: String?): Boolean {
        if (!isCurrentUrl(url)) return false
        return markFailed()
    }

    fun forceFailed(): Boolean {
        if (phase == Phase.FAILED) return false
        phase = Phase.FAILED
        return true
    }
}

internal fun mainFrameCallbackMatches(callbackUrl: String?, currentUrl: String?): Boolean {
    if (callbackUrl.isNullOrBlank() || currentUrl.isNullOrBlank()) return false
    return callbackUrl.substringBefore('#') == currentUrl.substringBefore('#')
}

internal fun dashboardProfileForLoad(
    scheduleEnabled: Boolean,
    activeProfile: DashboardProfile?,
    scheduledProfile: DashboardProfile
): DashboardProfile? = if (scheduleEnabled) scheduledProfile else activeProfile
