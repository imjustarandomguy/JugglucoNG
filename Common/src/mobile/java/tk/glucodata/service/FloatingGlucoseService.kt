package tk.glucodata.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.Display
import android.view.DisplayCutout
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.compose.runtime.PausableMonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.os.HandlerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.CurrentGlucoseSource
import tk.glucodata.DisplayDeltaSource
import tk.glucodata.GlucoseDelta
import tk.glucodata.HistoryRepositoryAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.MultiSensorSelection
import tk.glucodata.NotificationMultiSensorSource
import tk.glucodata.Notify
import tk.glucodata.SensorIdentity
import tk.glucodata.SensorSourceResolver
import tk.glucodata.ui.optOutOfForceDark
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.GlucoseRepository
import tk.glucodata.data.settings.FloatingSettingsRepository
import tk.glucodata.ui.overlay.FloatingDetailsCard
import tk.glucodata.ui.overlay.FloatingDetailsCardWidth
import tk.glucodata.ui.overlay.FloatingGlucoseOverlay
import tk.glucodata.ui.overlay.OverlayPosition
import tk.glucodata.ui.overlay.OverlayScreenArea
import tk.glucodata.ui.overlay.clampOverlayPixels
import tk.glucodata.ui.overlay.overlayPixels
import tk.glucodata.ui.overlay.overlayPosition
import tk.glucodata.ui.overlay.FloatingNextReading
import tk.glucodata.ui.overlay.FloatingOpenAppActivity
import tk.glucodata.ui.overlay.FloatingPillReading
import tk.glucodata.ui.overlay.nextOverlayFreshnessCheckDelay
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.PeerCurrentReading
import tk.glucodata.ui.overlay.FloatingIsland
import tk.glucodata.ui.SecondarySensorDisplay
import tk.glucodata.Natives

class FloatingGlucoseService : Service(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    companion object {
        private const val LOG_ID = "FloatingGlucose"
        private const val FLOATING_HISTORY_WINDOW_MS = 6L * 60L * 60L * 1000L

        internal fun displayCutoutBounds(display: Display?): Rect? =
            if (android.os.Build.VERSION.SDK_INT >= 29 && display != null) {
                display.cutout?.boundsForEdge(islandEdge(display.rotation))
            } else {
                null
            }

        @RequiresApi(29)
        private fun DisplayCutout.boundsForEdge(edge: CutoutEdge): Rect? = when (edge) {
            CutoutEdge.LEFT -> boundingRectLeft
            CutoutEdge.RIGHT -> boundingRectRight
            CutoutEdge.BOTTOM -> boundingRectBottom
            else -> boundingRectTop
        }.takeUnless { it.isEmpty }

        private fun islandEdge(rotation: Int?): CutoutEdge = when (rotation) {
            Surface.ROTATION_90 -> CutoutEdge.LEFT
            Surface.ROTATION_180 -> CutoutEdge.BOTTOM
            Surface.ROTATION_270 -> CutoutEdge.RIGHT
            else -> CutoutEdge.TOP
        }
    }

    enum class CutoutEdge {
        NONE,
        TOP,
        BOTTOM,
        LEFT,
        RIGHT
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()
    
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private var windowManager: WindowManager? = null
    private var composeView: ComposeView? = null
    // The view actually attached to the WindowManager; see CutoutAwareContainer.
    private var overlayRoot: View? = null
    private lateinit var layoutParams: WindowManager.LayoutParams
    
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // The details card has its own window, so opening it never resizes or moves the pill.
    private var detailsRoot: View? = null
    // The WindowManager the card went in through: the pill's; see FloatingDetailsWindow.
    private var detailsHost: WindowManager? = null
    // Event times (uptime): of the touch outside the card that last closed it, and of the
    // last touch down on the pill; see FloatingDetailsWindow.closedByThisTap.
    private var detailsClosedByTouchAt = Long.MIN_VALUE
    private var pillTouchDownAt = 0L
    // The card's background opacity, followed from the settings: a card opens with it, and follows it.
    private val detailsOpacity = MutableStateFlow(FloatingSettingsRepository.DEFAULT_DETAILS_OPACITY)
    // Whether the card is open; while it is, the freshness clock keeps its age going.
    private val detailsShown = MutableStateFlow(false)
    // The pill's and the card's one freshness clock; see runFreshnessClock.
    private val freshnessNow = MutableStateFlow(System.currentTimeMillis())
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private lateinit var settingsRepository: FloatingSettingsRepository
    private val glucoseRepository = GlucoseRepository()

    private val presence = FloatingPillPresence()
    // The pill's readings, followed only while the screen is on; see loadHistory.
    private val history = MutableStateFlow<List<GlucosePoint>>(emptyList())
    private var historyJob: Job? = null
    // Whether the readings arrived since the screen came on; see resolveReadings.
    private var readingsArrived = false

    // The reading the pill shows, resolved here from the readings and the live value;
    // see resolvePillReading. Asked for on each change of either, and by the self-check.
    private val reading = MutableStateFlow(FloatingPillReading.NONE)
    private val resolveRequests = Channel<Unit>(Channel.CONFLATED)
    private var resolvedInputs: FloatingPillWatchdog.ResolveInputs? = null
    // "Show secondary value", followed from the settings: the peer sensors are resolved for it.
    private val showSecondary = MutableStateFlow(false)
    // "Show delta" and its interval, followed from the settings too.
    private val deltaSettings = MutableStateFlow(false to GlucoseDelta.DEFAULT_INTERVAL_MINUTES)
    // The resolver, the refresh bus and the self-check: like the readings, screen on only.
    private var screenJob: Job? = null

    // The pill's check on itself; see FloatingPillWatchdog and checkPill.
    private val watchdog = FloatingPillWatchdog()
    // The revision of the reading the pill last drew; written from its draw pass.
    private var drawnRevision = -1L
    private val frameRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    // The pill's window is removed while the screen is off and when it changes host,
    // but its composition stays, so that it comes back with its settings instead of a
    // first frame of defaults. It therefore runs on this recomposer rather than its
    // window's, which ends with the window, and its frames pause while the screen is off.
    // They come from FloatingPillFrameClock, not Compose's vsync-only clock, so that the
    // composition keeps up with no window and in the background; see there.
    private lateinit var pillFrameClock: PausableMonotonicFrameClock
    private lateinit var pillRecomposer: Recomposer

    // At screen on the pill's window goes back in only once its composition holds the
    // reading handed to it (see FloatingPillPresence): asked from the composition's apply
    // pass and done after it, or COMPOSE_TIMEOUT_MS after the readings at the latest.
    private val updatePillWindowLater = Runnable { updatePillWindow() }
    private var composeTimeoutPosted = false
    private val composeTimedOut = Runnable {
        composeTimeoutPosted = false
        presence.onComposeTimedOut()
        updatePillWindow()
    }
    private var reattachRetryAttempt = 0
    private val retryAttachPill = Runnable {
        if (presence.shown && presence.screenOn && (hostWindowManager == null || overlayRoot?.isAttachedToWindow != true)) {
            tk.glucodata.Log.i(LOG_ID, "retrying pill attach (attempt $reattachRetryAttempt)")
            detachPill()
            attachPill()
        }
    }
    private val configChangedUpdate = Runnable {
        if (overlayRoot == null) return@Runnable
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (power.isInteractive != presence.screenOn) {
            updateForScreen()
        } else if (presence.shown && (hostWindowManager == null || overlayRoot?.isAttachedToWindow != true)) {
            tk.glucodata.Log.i(LOG_ID, "config changed with detached pill; reattaching")
            resetReattachRetry()
            detachPill()
            attachPill()
        }
        overlayRoot?.requestApplyInsets()
        // Freeform too: a spot that was fine in portrait can be off-screen in
        // landscape.
        applyOverlayPlacement()
    }
    // When the screen came on (uptime) until the pill's window is back, for its log line.
    private var screenOnAt = 0L

    override fun onCreate() {
        super.onCreate()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsRepository = FloatingSettingsRepository(this)
        glucoseRepository.refreshSensorSerial()

        val ui = AndroidUiDispatcher.Main
        pillFrameClock = PausableMonotonicFrameClock(
            FloatingPillFrameClock(Choreographer.getInstance(), HandlerCompat.createAsync(Looper.getMainLooper()))
        ).apply { pause() }
        pillRecomposer = Recomposer(ui + pillFrameClock)
        serviceScope.launch(ui + pillFrameClock) { pillRecomposer.runRecomposeAndApplyChanges() }
        serviceScope.launch { runFreshnessClock() }

        setupOverlay()
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        updateForScreen()
        observeSettings()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        
        // Satisfy Foreground Service requirement immediately
        // Same id as the glucose notification, so both services share one; forget what it showed
        // and repost it over the placeholder.
        startForeground(tk.glucodata.Notify.GLUCOSE_NOTIFICATION_ID, createForegroundNotification())
        tk.glucodata.Notify.forgetPublishedOngoingContent()
        tk.glucodata.Notify.showoldglucose()
    }

    private fun createForegroundNotification(): android.app.Notification {
        // Notify's glucose channel, unchanged: another name here would relabel it in system settings.
        tk.glucodata.Notify.ensureNotificationChannels(applicationContext)
        val builder = android.app.Notification.Builder(this, tk.glucodata.Notify.GLUCOSE_CHANNEL_ID)
        
        val prefs = getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val hideIcon = prefs.getBoolean("notification_hide_status_icon", false)
        val icon = if (hideIcon) tk.glucodata.R.drawable.transparent_icon else tk.glucodata.R.drawable.novalue
        
        return builder.setOngoing(true)
            .setSmallIcon(icon)
            .setContentTitle(getString(tk.glucodata.R.string.app_name))
            .setContentText("Service is running")
            .setCategory(android.app.Notification.CATEGORY_SERVICE)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        // If the system kills the service, recreate it with a null intent
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // State for Dynamic Island
    internal data class CutoutData(
        /** The cutout's extent along the docked edge: the gap between the pill's two labels. */
        val size: androidx.compose.ui.unit.Dp,
        val edge: CutoutEdge,
        /** Distance from the docked edge to the middle of the cutout, 0 when not known. */
        val centre: androidx.compose.ui.unit.Dp = 0.dp,
        /** The status bar's height, 0 when unknown: how tall the island can grow at the top. */
        val barHeight: androidx.compose.ui.unit.Dp = 0.dp,
        val anchor: FloatingIsland.CutoutAnchor? = null,
    )
    private val cutoutData = kotlinx.coroutines.flow.MutableStateFlow(CutoutData(0.dp, CutoutEdge.NONE))
    private var dynamicIslandEnabled = false
    // Freeform placement is kept screen-relative and resolved against the current
    // screen area on every placement; see OverlayPosition.
    private var freeformPosition = OverlayPosition.CENTRE
    // Pixel position from before #685, converted once the overlay has a size.
    private var legacyPixelPosition: Pair<Int, Int>? = null
    private var screenArea: OverlayScreenArea? = null
    private var dragging = false
    // Where the pill goes: the app's WindowManager or FloatingAccessibilityService's; see attachToHost.
    private var pillHost: WindowManager? = null
    // The WindowManager the pill is attached through, or null while it is off screen.
    private var hostWindowManager: WindowManager? = null

    private fun setupOverlay() {
        if (composeView != null) return

        val root = CutoutAwareContainer(
            this,
            onTouchDown = { pillTouchDownAt = it },
        ) { v, insets ->
            cutoutData.value = if (android.os.Build.VERSION.SDK_INT >= 28) {
                resolveCutoutData(v, insets.displayCutout, statusBarTop(insets))
            } else {
                CutoutData(0.dp, resolveIslandEdge(v))
            }
            if (dynamicIslandEnabled) {
                applyOverlayPlacement()
            }
        }.apply {
            // Keep a resized pill on screen, including an island docked near a corner.
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                val resized = right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop
                val needsPlacement = if (dynamicIslandEnabled) cutoutData.value.anchor != null else !dragging
                if (resized && needsPlacement) {
                    applyOverlayPlacement()
                }
            }
            // Compose looks the view-tree owners up from the window's rootView,
            // which is this container now — the owners have to live here.
            setViewTreeLifecycleOwner(this@FloatingGlucoseService)
            setViewTreeViewModelStoreOwner(this@FloatingGlucoseService)
            setViewTreeSavedStateRegistryOwner(this@FloatingGlucoseService)
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    resetReattachRetry()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    // detachPill() clears hostWindowManager before removing the view; if it is still
                    // set, the system (e.g. Android Auto / Car Mode display transition) detached it.
                    if (hostWindowManager != null) {
                        tk.glucodata.Log.i(LOG_ID, "pill window detached unexpectedly; scheduling reattach")
                        hostWindowManager = null
                        closeDetails()
                        if (presence.shown && presence.screenOn) {
                            scheduleReattachRetry()
                        }
                    }
                }
            })
        }
        overlayRoot = root
        root.optOutOfForceDark()

        composeView = ComposeView(this).apply {
            setParentCompositionContext(pillRecomposer)
            setViewCompositionStrategy(
                ViewCompositionStrategy.DisposeOnLifecycleDestroyed(this@FloatingGlucoseService)
            )
            setContent {
                FloatingGlucoseOverlay(
                    repository = settingsRepository,
                    historyFlow = history,
                    readingFlow = reading,
                    freshnessNowFlow = freshnessNow,
                    frameRequests = frameRequests,
                    onReadingDrawn = { drawnRevision = it },
                    onReadingComposed = { onPillComposed(it) },
                    onUpdatePosition = { x, y -> updateViewPosition(x, y) },
                    onDragFinished = { persistViewPosition() },
                    cutoutDataFlow = cutoutData,
                    onToggleDetails = { toggleDetails() },
                    onTapNotOpened = { tapNotOpened(it) },
                    onOpenApp = {
                        closeDetails()
                        openApp()
                    },
                )
            }
        }
        
        // ... (LayoutParams init)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or 
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or 
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            layoutParams.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        
        // Initial position; corrected once the overlay has been measured.
        val savedPosition = settingsRepository.getPosition()
        if (savedPosition != null) {
            freeformPosition = savedPosition
        } else {
            // Before #685 a fresh install started at (100, 100) px; keep that spot.
            legacyPixelPosition = settingsRepository.getLegacyPixelPosition() ?: (100 to 100)
        }
        screenArea = currentScreenArea()
        layoutParams.gravity = Gravity.TOP or Gravity.START
        placeFreeform()

        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // updatePillWindow adds it once the settings and readings are known.
        // The layout listener places it again once it has its size.
    }
    
    private fun toggleDetails() {
        if (detailsRoot != null) {
            closeDetails()
            tapNotOpened("the card was open, closed it")
            return
        }
        if (FloatingDetailsWindow.closedByThisTap(detailsClosedByTouchAt, pillTouchDownAt)) {
            tapNotOpened("its touch closed the card")
            return
        }
        openDetails()
    }

    /** The trace line for a tap on the pill that does not open the details card: why not. */
    private fun tapNotOpened(reason: String) {
        tk.glucodata.Log.i(LOG_ID, "tap: $reason")
    }

    /**
     * Opens the card beside the pill, on the side with room: away from the edge
     * an island is docked to; for the free pill below it in the top half of the
     * screen and above it in the bottom half, aligned to its nearer side edge.
     * It goes in beside the pill, through the pill's WindowManager and as its window
     * type, so it shows wherever the pill does (FloatingDetailsWindow): over the status
     * bar and the lock screen too, for the pill drawn there. It shows the pill's reading,
     * and follows it while open.
     */
    private fun openDetails() {
        val app = windowManager ?: return tapNotOpened("no window manager")
        // The pill is off screen: there is nothing to open the card beside.
        val host = hostWindowManager ?: return tapNotOpened("the pill has no window")
        val anchor = overlayRoot ?: return tapNotOpened("the pill has no view")
        val location = IntArray(2)
        anchor.getLocationOnScreen(location)
        val pillLeft = location[0]
        val pillTop = location[1]
        val pillRight = pillLeft + anchor.width
        val pillBottom = pillTop + anchor.height
        val pillCentreX = (pillLeft + pillRight) / 2
        val pillCentreY = (pillTop + pillBottom) / 2
        val screen = displaySizePx()
        val density = resources.displayMetrics.density
        val gap = (6 * density).toInt()
        val margin = (8 * density).toInt()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            FloatingDetailsWindow.type(layoutParams.type),
            // Outside touches still reach the app below; the card only closes on them.
            FloatingDetailsWindow.FLAGS,
            PixelFormat.TRANSLUCENT
        )
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val cardWidth = (FloatingDetailsCardWidth.value * density).toInt()
        // Left edge for a card centred on, or aligned with, the pill, kept on screen.
        fun cardLeft(left: Int) = left.coerceIn(margin, maxOf(margin, screen.x - cardWidth - margin))
        val islandEdge = if (dynamicIslandEnabled) currentIslandEdge() else null
        when (islandEdge) {
            CutoutEdge.LEFT -> {
                params.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                params.x = pillRight + gap
                params.y = pillCentreY - screen.y / 2
            }
            CutoutEdge.RIGHT -> {
                params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                params.x = screen.x - pillLeft + gap
                params.y = pillCentreY - screen.y / 2
            }
            CutoutEdge.BOTTOM -> {
                params.gravity = Gravity.BOTTOM or Gravity.START
                params.x = cardLeft(pillCentreX - cardWidth / 2)
                params.y = screen.y - pillTop + gap
            }
            CutoutEdge.TOP, CutoutEdge.NONE -> {
                params.gravity = Gravity.TOP or Gravity.START
                params.x = cardLeft(pillCentreX - cardWidth / 2)
                params.y = pillBottom + gap
            }
            null -> {
                val below = pillCentreY < screen.y / 2
                val alignStart = pillCentreX < screen.x / 2
                params.gravity = (if (below) Gravity.TOP else Gravity.BOTTOM) or Gravity.START
                params.x = cardLeft(if (alignStart) pillLeft else pillRight - cardWidth)
                params.y = if (below) pillBottom + gap else screen.y - pillTop + gap
            }
        }

        val root = OutsideTouchContainer(this) { touchAt ->
            detailsClosedByTouchAt = touchAt
            closeDetails()
        }.apply {
            setViewTreeLifecycleOwner(this@FloatingGlucoseService)
            setViewTreeViewModelStoreOwner(this@FloatingGlucoseService)
            setViewTreeSavedStateRegistryOwner(this@FloatingGlucoseService)
        }
        root.optOutOfForceDark()
        val card = ComposeView(this).apply {
            // Reuse the pill's recomposer and FloatingPillFrameClock: avoids creating a
            // fresh WindowRecomposer on tap and keeps async card updates working on One UI.
            setParentCompositionContext(pillRecomposer)
            setContent {
                val opacity by detailsOpacity.collectAsState()
                FloatingDetailsCard(
                    readingFlow = reading,
                    freshnessNowFlow = freshnessNow,
                    isDark = androidx.compose.foundation.isSystemInDarkTheme(),
                    onOpenApp = {
                        closeDetails()
                        openApp()
                    },
                    onQuickEntry = if (tk.glucodata.quickLogButtonsEnabled(this@FloatingGlucoseService)) {
                        { type ->
                            closeDetails()
                            tk.glucodata.ui.overlay.openFloatingQuickEntry(this@FloatingGlucoseService, type)
                        }
                    } else {
                        null
                    },
                    backgroundOpacity = opacity,
                )
            }
        }
        root.addView(
            card,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        )
        // As the pill does: an app overlay if the accessibility host refuses it.
        // No timeout: the card stays until a tap outside it, the pill, or screen off closes it.
        val added = addDetails(host, root, params) || (
            host !== app && addDetails(app, root, params.apply {
                type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                token = null
            })
        )
        if (added) tk.glucodata.Log.i(LOG_ID, "tap: card opened as ${windowTypeName(params.type)}")
    }

    /** Adds the card's window; a refusal is logged, for the tap that then opens nothing. */
    private fun addDetails(host: WindowManager, root: View, params: WindowManager.LayoutParams): Boolean =
        try {
            host.addView(root, params)
            detailsRoot = root
            detailsHost = host
            detailsShown.value = true
            true
        } catch (e: Exception) {
            tk.glucodata.Log.i(LOG_ID, "tap: card not added as ${windowTypeName(params.type)}: $e")
            false
        }

    private fun windowTypeName(type: Int): String =
        if (type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) "accessibility overlay" else "app overlay"

    private fun closeDetails() {
        val root = detailsRoot ?: return
        val host = detailsHost
        detailsRoot = null
        detailsHost = null
        detailsShown.value = false
        try {
            host?.removeView(root)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** At once, or after the user unlocks while the keyguard is up; see FloatingOpenAppActivity. */
    private fun openApp() {
        FloatingOpenAppActivity.open(this)
    }

    private fun updateViewPosition(xDelta: Int, yDelta: Int) {
        val root = overlayRoot ?: return
        if (windowManager == null) return
        // The card is placed against the pill; it would be left behind.
        closeDetails()
        if (!dragging) {
            // Re-read once per drag, in case the screen changed since the last placement.
            dragging = true
            screenArea = currentScreenArea()
        }

        val area = screenArea
        val x = layoutParams.x + xDelta
        val y = layoutParams.y + yDelta
        if (area != null) {
            val (clampedX, clampedY) = clampOverlayPixels(x, y, area, root.width, root.height)
            layoutParams.x = clampedX
            layoutParams.y = clampedY
            freeformPosition = overlayPosition(clampedX, clampedY, area, root.width, root.height, freeformPosition)
        } else {
            layoutParams.x = x
            layoutParams.y = y
        }

        try {
            hostWindowManager?.updateViewLayout(overlayRoot, layoutParams)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** Full display size in pixels: the overlay windows are laid out in screen coordinates. */
    @Suppress("DEPRECATION")
    private fun displaySizePx(): android.graphics.Point {
        val wm = windowManager ?: return android.graphics.Point(Int.MAX_VALUE, Int.MAX_VALUE)
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bounds = wm.maximumWindowMetrics.bounds
            return android.graphics.Point(bounds.width(), bounds.height())
        }
        val metrics = android.util.DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        return android.graphics.Point(metrics.widthPixels, metrics.heightPixels)
    }

    private fun statusBarHeightPx(): Int {
        val wm = windowManager ?: return 0
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            return wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
        }
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun persistViewPosition() {
        dragging = false
        if (dynamicIslandEnabled) return
        // A reading can resize the pill mid-drag, when the layout listener stands
        // back; place it again with the final size before saving.
        applyOverlayPlacement()
        settingsRepository.savePosition(freeformPosition)
    }


    private fun observeSettings() {
        serviceScope.launch {
            UiRefreshBus.events.collectLatest {
                glucoseRepository.refreshSensorSerial()
            }
        }

        serviceScope.launch {
            settingsRepository.detailsOpacity.collect { detailsOpacity.value = it }
        }

        serviceScope.launch {
            settingsRepository.showSecondary.collect { showSecondary.value = it }
        }

        serviceScope.launch {
            combine(settingsRepository.showDelta, settingsRepository.deltaIntervalMinutes, ::Pair)
                .collect { deltaSettings.value = it }
        }

        serviceScope.launch {
            settingsRepository.isEnabled.collectLatest { enabled ->
                if (!enabled) {
                    FloatingAccessibilityService.syncAvailability(this@FloatingGlucoseService)
                    stopSelf()
                }
            }
        }
        
        // Picks up "Reset position" from settings. Our own saves echo back unchanged.
        serviceScope.launch {
            settingsRepository.position.collectLatest { saved ->
                if (saved != null && saved != freeformPosition) {
                    freeformPosition = saved
                    legacyPixelPosition = null
                    applyOverlayPlacement()
                }
            }
        }

        serviceScope.launch {
            combine(
                settingsRepository.isDynamicIslandEnabled,
                settingsRepository.tapShowsDetails,
                settingsRepository.isAboveStatusBar,
                FloatingAccessibilityService.windowManager,
            ) { island, tapShowsDetails, aboveStatusBar, accessibilityWm ->
                // "Over the status bar" is there to open the details card from the status bar.
                // This service runs only while floating glucose is on.
                val wanted = FloatingAccessibilityAvailability.wanted(enabled = true, tapShowsDetails, aboveStatusBar)
                FloatingAccessibilityService.setAvailable(this@FloatingGlucoseService, wanted)
                island to (if (wanted && accessibilityWm != null) accessibilityWm else windowManager)
            }.distinctUntilChanged().collect { (island, host) ->
                dynamicIslandEnabled = island
                attachToHost(host)
                applyOverlayPlacement()
            }
        }
    }

    /**
     * Puts the pill through [host] from now on: FloatingAccessibilityService's
     * WindowManager to draw it over the status bar (app overlays sit under the
     * status bar window, which takes every touch in its strip), else the app's.
     */
    private fun attachToHost(host: WindowManager?) {
        if (host == null || host === pillHost) return
        pillHost = host
        detachPill()
        updatePillWindow()
    }

    /** Adds or removes the pill as [presence] says. */
    private fun updatePillWindow() {
        if (presence.awaitingComposition) {
            if (!composeTimeoutPosted) {
                composeTimeoutPosted = true
                mainHandler.postDelayed(composeTimedOut, FloatingPillPresence.COMPOSE_TIMEOUT_MS)
            }
        } else if (composeTimeoutPosted) {
            composeTimeoutPosted = false
            mainHandler.removeCallbacks(composeTimedOut)
        }
        if (presence.shown) {
            attachPill()
            if (screenOnAt != 0L && hostWindowManager != null) logScreenOnWindow()
        } else {
            detachPill()
        }
    }

    /** From the pill's composition, each time one of its recompositions has been applied. */
    private fun onPillComposed(revision: Long) {
        val awaiting = presence.awaitingComposition
        presence.onReadingComposed(revision)
        // After the apply pass, not within it: the window's attach measures the composition.
        if (awaiting && presence.shown) {
            mainHandler.removeCallbacks(updatePillWindowLater)
            mainHandler.post(updatePillWindowLater)
        }
    }

    /**
     * The one line per screen on, as the pill's window goes back in: the reading handed
     * to the pill, and whether its composition held that one before the window's first
     * frame ("composed"), or the window had to go in without it ("NOT composed").
     */
    private fun logScreenOnWindow() {
        val handed = reading.value
        val composed = presence.composedRevision
        val after = SystemClock.uptimeMillis() - screenOnAt
        screenOnAt = 0L
        val time = if (handed.readingTime > 0L) {
            android.text.format.DateFormat.format("HH:mm:ss", handed.readingTime)
        } else {
            "none"
        }
        val value = handed.snapshot?.primaryStr ?: handed.point?.value?.toString() ?: NotificationMultiSensorSource.UNAVAILABLE_VALUE
        val state = when {
            composed == null -> "first composition"
            composed >= handed.revision -> "composed before its first frame"
            else -> "NOT composed before its first frame (composed rev $composed)"
        }
        tk.glucodata.Log.i(
            LOG_ID,
            "screen on: pill window added after $after ms with reading $time $value rev ${handed.revision}, $state",
        )
    }

    /** Adds the pill through [pillHost], or as an app overlay if that host refuses it. */
    private fun attachPill() {
        val root = overlayRoot ?: return
        val app = windowManager ?: return
        val host = pillHost ?: return
        if (hostWindowManager != null && root.isAttachedToWindow) return
        if (hostWindowManager != null) {
            // Stale host reference after an unobserved detach; clear before re-adding.
            hostWindowManager = null
        }
        forceLayoutTree(root)
        val attached = addOverlay(host, root) || (host !== app && addOverlay(app, root))
        if (attached) {
            resetReattachRetry()
        } else if (presence.shown && presence.screenOn) {
            scheduleReattachRetry()
        }
    }

    private fun scheduleReattachRetry() {
        val delayMs = FloatingPillWatchdog.reattachBackoffMillis(reattachRetryAttempt) ?: return
        reattachRetryAttempt++
        mainHandler.removeCallbacks(retryAttachPill)
        mainHandler.postDelayed(retryAttachPill, delayMs)
    }

    private fun resetReattachRetry() {
        reattachRetryAttempt = 0
        mainHandler.removeCallbacks(retryAttachPill)
    }

    /**
     * Has every view of the pill measured afresh at its new window's first layout, as a
     * rotation does (a window's resize or new configuration forces the layout of every view
     * in it). Without this a pill that grew while off screen came back clipped on one side
     * until a rotation, or a later reading of another width.
     *
     * Its composition goes on without a window: at screen on it composes the new reading,
     * 9.8 to 10.2 say, before the window goes back. With no window the composition asks
     * the views for no layout, so the new window took their measures from the views' cache,
     * as wide as the last window, and the composition's root kept the width it was last
     * allowed: its last window's, from that window's first layout. The wider pill was laid
     * out past that width on both sides, and as its root's size had not changed, nothing
     * asked for a wider window.
     */
    private fun forceLayoutTree(view: View) {
        view.forceLayout()
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) forceLayoutTree(view.getChildAt(i))
        }
    }

    /** Removes the pill's window; its composition stays, see pillRecomposer. */
    private fun detachPill() {
        mainHandler.removeCallbacks(retryAttachPill)
        val root = overlayRoot ?: return
        val host = hostWindowManager ?: return
        closeDetails()
        hostWindowManager = null
        try {
            host.removeViewImmediate(root)
        } catch (e: Exception) {
            // Not attached; nothing to remove.
        }
    }

    private fun addOverlay(host: WindowManager, root: View): Boolean {
        layoutParams.type = if (host === windowManager) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        // addView stamps the host's window token into the params; clear the previous host's.
        layoutParams.token = null
        return try {
            host.addView(root, layoutParams)
            hostWindowManager = host
            root.requestApplyInsets()
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    /**
     * While the screen is off the pill's window is removed (an accessibility overlay
     * would also draw on the always-on display, where a fixed pill burns in), its
     * frames are paused and its readings are not followed: nothing runs for it, the
     * self-check included. When the screen comes on, its frames resume, the readings
     * are loaded again, and the pill goes back in a new window once they are in and
     * resolved, and its composition holds the reading resolved from them, so the new
     * window's first frame shows it; see FloatingPillPresence. The lock screen keeps it.
     * The details card closes with the screen, never to come back without a tap.
     */
    private fun updateForScreen() {
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val turnedOn = presence.onScreen(power.isInteractive)
        // Set from the state, not only on its changes, so the frames can never stay
        // paused under a pill on screen.
        if (presence.screenOn) pillFrameClock.resume() else pillFrameClock.pause()
        if (turnedOn) screenOnAt = SystemClock.uptimeMillis() else if (!presence.screenOn) screenOnAt = 0L
        if (turnedOn) {
            readingsArrived = false
            loadHistory()
            followReadings()
        } else if (!presence.screenOn) {
            resetReattachRetry()
            // detachPill closes it with the pill's window; this, even with no pill window in.
            closeDetails()
            historyJob?.cancel()
            historyJob = null
            screenJob?.cancel()
            screenJob = null
        }
        updatePillWindow()
    }

    /** Follows the readings, from a window that starts now, until the screen goes off. */
    private fun loadHistory() {
        historyJob?.cancel()
        historyJob = serviceScope.launch {
            glucoseRepository.getHistoryFlow(
                System.currentTimeMillis() - FLOATING_HISTORY_WINDOW_MS,
                Natives.getunit() == 1
            ).collect { points ->
                history.value = points
                readingsArrived = true
                resolveRequests.trySend(Unit)
            }
        }
    }

    /**
     * Until the screen goes off: resolves the pill's reading whenever it may have
     * changed, and has the pill check itself; see checkPill.
     */
    private fun followReadings() {
        screenJob?.cancel()
        screenJob = serviceScope.launch {
            launch { resolveReadings() }
            // Every reading path ends in a refresh request: a new live value, a reading
            // stored from the watch, a calibration. The current value is skipped: the
            // readings, loading now, ask for the first resolution.
            launch { UiRefreshBus.revision.drop(1).collect { resolveRequests.trySend(Unit) } }
            // And for the secondary slot: the setting, and the sensors selected beside the main one.
            launch { showSecondary.drop(1).collect { resolveRequests.trySend(Unit) } }
            launch { MultiSensorSelection.revision.drop(1).collect { resolveRequests.trySend(Unit) } }
            launch { deltaSettings.drop(1).collect { resolveRequests.trySend(Unit) } }
            launch { checkPillPeriodically() }
        }
    }

    /**
     * Resolves the pill's reading on each request, one at a time, off the main thread.
     * The pill goes on screen after the first resolution from the readings loaded since
     * the screen came on, once it has composed it, so its first frame already shows them.
     */
    private suspend fun resolveReadings() {
        while (true) {
            resolveRequests.receive()
            val points = history.value
            val includePeers = showSecondary.value
            val (showDelta, deltaInterval) = deltaSettings.value
            val loaded = readingsArrived
            val (resolved, inputs) = withContext(Dispatchers.IO) {
                resolvePillReading(points, includePeers, showDelta, deltaInterval)
            }
            val current = reading.value
            if (resolved.copy(revision = current.revision) != current) {
                reading.value = resolved.copy(revision = current.revision + 1)
            }
            // The card follows the reading; with none left it has nothing to show.
            if (resolved.point == null) closeDetails()
            resolvedInputs = inputs
            if (loaded) {
                presence.onReadingsLoaded(reading.value.revision)
                updatePillWindow()
            }
        }
    }

    /**
     * The newest reading and the current value as the notification resolves it,
     * except while the live source still holds an older reading than one stored
     * since: then the stored one, resolved as it will be once current, instead of the
     * older live one for the minutes until that expires. The readings are the resolved
     * sensor's own; with none of them, the current value stands for the newest. With
     * the sensor's reading interval, for the time to the next reading, from its kind or
     * the readings' spacing. With [includePeers] and no secondary value of its own, the
     * current readings of the peer sensors selected beside it too, for the secondary
     * slot, a selected peer without a current reading as unavailable; see
     * SecondarySensorDisplay.fallback.
     */
    private fun resolvePillReading(
        points: List<GlucosePoint>,
        includePeers: Boolean,
        showDelta: Boolean,
        deltaIntervalMinutes: Int,
    ): Pair<FloatingPillReading, FloatingPillWatchdog.ResolveInputs> {
        val sensorId = SensorIdentity.resolveMainSensor()
        val liveTime = liveReadingTime(sensorId)
        val live = runCatching { CurrentDisplaySource.resolveCurrent(Notify.glucosetimeout, sensorId) }.getOrNull()
        val resolvedSensorId = live?.sensorId ?: sensorId
        val sensorPoints = points.filter {
            resolvedSensorId != null && SensorIdentity.matches(it.sensorSerial, resolvedSensorId)
        }
        val newest = sensorPoints.lastOrNull()
        val snapshot = if (newest != null && FloatingPillWatchdog.storeIsAheadOfLive(liveTime, newest.timestamp)) {
            runCatching {
                CurrentDisplaySource.resolveIncomingReading(
                    reading = LiveReadingLanes.stock(newest.value, newest.rawValue),
                    rate = Float.NaN,
                    targetTimeMillis = newest.timestamp,
                    preferredSensorId = resolvedSensorId,
                    source = "history",
                )
            }.getOrNull()
        } else {
            live
        }
        val point = newest ?: snapshot?.let {
            GlucosePoint(it.autoValue, "", it.timeMillis, it.rawValue, it.rate, it.sensorId)
        }
        val sensorKind = runCatching {
            SensorSourceResolver.resolveSensorKind(resolvedSensorId, SensorSourceResolver.SENSOR_KIND_UNKNOWN)
        }.getOrDefault(SensorSourceResolver.SENSOR_KIND_UNKNOWN)
        val interval = FloatingNextReading.intervalMillis(
            sensorKind = sensorKind,
            readingTimes = sensorPoints.takeLast(FloatingNextReading.SPACING_READINGS).map { it.timestamp },
        )
        val peers = if (includePeers && snapshot?.secondaryStr.isNullOrBlank()) {
            runCatching {
                val selectedPeers = SecondarySensorDisplay.selectedPeers(resolvedSensorId)
                val freshPeers = SecondarySensorDisplay.resolvePeers(selectedPeers)
                selectedPeers.map { id ->
                    freshPeers.firstOrNull { it.sensorId == id } ?: PeerCurrentReading(
                        id, NotificationMultiSensorSource.UNAVAILABLE_VALUE, null, Float.NaN, 0L, available = false,
                    )
                }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val deltaText = runCatching { DisplayDeltaSource.resolve(showDelta, snapshot, deltaIntervalMinutes) }.getOrDefault("")
        return FloatingPillReading(
            point = point,
            snapshot = snapshot,
            sensorId = resolvedSensorId,
            intervalMillis = interval,
            peers = peers,
            deltaText = deltaText,
            deltaIntervalMinutes = deltaIntervalMinutes,
        ) to FloatingPillWatchdog.ResolveInputs(sensorId, liveTime)
    }

    /**
     * The pill's and the details card's one freshness clock: re-reads the wall clock from
     * each new reading until it is stale, and on while the card shows its age; see
     * nextOverlayFreshnessCheckDelay. A peer sensor's reading in the secondary slot, or
     * the value the delta belongs to, can go stale before the main reading, with no other
     * reading coming: until it is, the clock wakes for it too.
     */
    private suspend fun runFreshnessClock() {
        combine(
            reading.map { it.readingTime to (listOf(it.snapshot?.timeMillis ?: 0L) + it.peers.map { peer -> peer.timeMillis }) }
                .distinctUntilChanged(),
            detailsShown,
        ) { times, shown -> times to shown }
            .collectLatest { (times, shown) ->
                val (time, otherTimes) = times
                while (true) {
                    val now = System.currentTimeMillis()
                    freshnessNow.value = now
                    val wait = (otherTimes.map { nextOverlayFreshnessCheckDelay(it, now) } +
                        nextOverlayFreshnessCheckDelay(time, now, ageShown = shown)).filterNotNull().minOrNull()
                    delay(wait ?: break)
                }
            }
    }

    /** Time of the live reading the current value is resolved with, or 0 when there is none. */
    private fun liveReadingTime(sensorId: String?): Long =
        runCatching { CurrentGlucoseSource.getFresh(Notify.glucosetimeout, sensorId)?.timeMillis }
            .getOrNull() ?: 0L

    /**
     * While the screen is on: checks the pill every CHECK_INTERVAL_MS, and VERIFY_DELAY_MS
     * after each new reading it is handed and after each repair, so a reading that does
     * not reach the screen is noticed at once and a missed event is caught within the
     * interval. Plain delays on the main looper: they never wake the device, and the
     * screen-off path cancels them with the rest.
     */
    private suspend fun checkPillPeriodically() {
        var verified = reading.value.revision
        var wait = FloatingPillWatchdog.CHECK_INTERVAL_MS
        while (true) {
            val handed = withTimeoutOrNull(wait) { reading.first { it.revision != verified } }
            if (handed != null) {
                verified = handed.revision
                delay(FloatingPillWatchdog.VERIFY_DELAY_MS)
            }
            wait = if (checkPill()) {
                FloatingPillWatchdog.VERIFY_DELAY_MS
            } else {
                FloatingPillWatchdog.CHECK_INTERVAL_MS
            }
        }
    }

    /** One check of the pill; true when something was repaired, to look again soon. */
    private suspend fun checkPill(): Boolean {
        // A missed SCREEN_OFF would otherwise keep the pill and this check going.
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (power.isInteractive != presence.screenOn) updateForScreen()
        if (!presence.shown) return false
        if (hostWindowManager == null || overlayRoot?.isAttachedToWindow != true) {
            tk.glucodata.Log.i(LOG_ID, "pill window missing while shown; reattaching")
            detachPill()
            attachPill()
            return hostWindowManager != null
        }

        val serial = glucoseRepository.currentSerial.value
        val storedNewest = if (serial.isBlank()) 0L else withContext(Dispatchers.IO) {
            HistoryRepositoryAccess.getLatestTimestampForSensorBlocking(serial)
        }
        val sensorId = SensorIdentity.resolveMainSensor()
        val action = watchdog.check(
            storedNewest = storedNewest,
            loadedNewest = history.value.lastOrNull()?.timestamp ?: 0L,
            inputsNow = FloatingPillWatchdog.ResolveInputs(sensorId, liveReadingTime(sensorId)),
            inputsResolved = resolvedInputs,
            handed = reading.value.revision,
            drawn = drawnRevision,
        )
        if (action != FloatingPillWatchdog.Action.NONE) {
            tk.glucodata.Log.i(LOG_ID, "pill behind: $action")
        }
        when (action) {
            FloatingPillWatchdog.Action.NONE -> return false
            // Its emission asks for a resolution.
            FloatingPillWatchdog.Action.RELOAD -> loadHistory()
            FloatingPillWatchdog.Action.RESOLVE -> resolveRequests.trySend(Unit)
            FloatingPillWatchdog.Action.REDRAW -> redrawPill()
            FloatingPillWatchdog.Action.REATTACH -> {
                detachPill()
                attachPill()
            }
        }
        return true
    }

    /**
     * What a tap does to the pill, without the tap: pending state changes are applied
     * and its recomposer runs a frame, then its window redraws from the root down (an
     * invalidation from the root also redraws a child whose own was lost).
     */
    private fun redrawPill() {
        Snapshot.sendApplyNotifications()
        frameRequests.tryEmit(Unit)
        val root = overlayRoot ?: return
        invalidateTree(root)
        root.requestLayout()
    }

    private fun invalidateTree(view: View) {
        view.invalidate()
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) invalidateTree(view.getChildAt(i))
        }
    }

    private val screenStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateForScreen()
        }
    }

    /** The status bar's height in px, whether or not it is showing right now. */
    @Suppress("DEPRECATION")
    private fun statusBarTop(insets: WindowInsets): Int =
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        } else {
            insets.stableInsetTop
        }

    @Suppress("DEPRECATION")
    private fun resolveCutoutData(
        anchorView: View?,
        windowCutout: DisplayCutout?,
        statusBarPx: Int,
    ): CutoutData {
        val density = resources.displayMetrics.density
        val display = anchorView?.display ?: windowManager?.defaultDisplay
        val edge = islandEdge(display?.rotation)
        // Window insets are relative to the overlay window. Use them for the label gap
        // when needed, and reserve automatic placement for display coordinates.
        val displayBounds = displayCutoutBounds(display)
        val gapBounds = displayBounds ?: if (android.os.Build.VERSION.SDK_INT >= 29) {
            windowCutout?.boundsForEdge(edge)
        } else {
            when (edge) {
                CutoutEdge.LEFT -> windowCutout?.boundingRects?.minByOrNull { it.left }
                CutoutEdge.RIGHT -> windowCutout?.boundingRects?.maxByOrNull { it.right }
                CutoutEdge.BOTTOM -> windowCutout?.boundingRects?.maxByOrNull { it.bottom }
                else -> windowCutout?.boundingRects?.minByOrNull { it.top }
            }
        }
        val gapPx = FloatingIsland.alongEdge(edge, gapBounds?.width() ?: 0, gapBounds?.height() ?: 0)
        val displaySize = if (display != null && displayBounds != null) {
            Point().also(display::getRealSize).takeIf { it.x > 0 && it.y > 0 }
        } else {
            null
        }
        val centrePx: Float
        val anchor: FloatingIsland.CutoutAnchor?
        if (displayBounds != null && displaySize != null) {
            val centreX = displayBounds.exactCenterX()
            val centreY = displayBounds.exactCenterY()
            anchor = if (FloatingIsland.isSide(edge)) {
                FloatingIsland.CutoutAnchor(centreY, displaySize.y)
            } else {
                FloatingIsland.CutoutAnchor(centreX, displaySize.x)
            }
            centrePx = FloatingIsland.cutoutCentre(edge, centreX, centreY, displaySize.x, displaySize.y)
        } else {
            anchor = null
            centrePx = 0f
        }
        return CutoutData(
            size = if (gapPx > 0) (gapPx / density).dp else 0.dp,
            edge = edge,
            centre = (centrePx / density).dp,
            barHeight = (statusBarPx.coerceAtLeast(0) / density).dp,
            anchor = anchor,
        )
    }

    /** The edge the island is docked to: the cutout's, or the rotation's on a screen without one. */
    private fun currentIslandEdge(): CutoutEdge =
        cutoutData.value.edge.takeIf { it != CutoutEdge.NONE } ?: resolveIslandEdge()

    @Suppress("DEPRECATION")
    private fun resolveIslandEdge(anchorView: View? = composeView): CutoutEdge =
        islandEdge(anchorView?.display?.rotation ?: windowManager?.defaultDisplay?.rotation)

    @Suppress("DEPRECATION")
    private fun applyOverlayPlacement() {
        val root = overlayRoot ?: return
        if (windowManager == null) return

        val cutout = cutoutData.value
        val anchor = cutout.anchor.takeIf { dynamicIslandEnabled }
        // The cutout and the window's centred gravity must share the full display frame.
        // A bottom navigation bar otherwise shifts the landscape label gap up by half its height.
        val layoutBehindNavigation = View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        root.systemUiVisibility = if (anchor != null) {
            root.systemUiVisibility or layoutBehindNavigation
        } else {
            root.systemUiVisibility and layoutBehindNavigation.inv()
        }

        if (dynamicIslandEnabled) {
            val islandEdge = currentIslandEdge()
            // The docked edge is physical, independent of the app's layout direction.
            layoutParams.gravity = when (islandEdge) {
                CutoutEdge.LEFT -> Gravity.LEFT or Gravity.CENTER_VERTICAL
                CutoutEdge.RIGHT -> Gravity.RIGHT or Gravity.CENTER_VERTICAL
                CutoutEdge.BOTTOM -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                else -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
            }
            val side = FloatingIsland.isSide(islandEdge)
            layoutParams.x = if (side) 0 else anchor?.windowOffset(root.width) ?: 0
            layoutParams.y = if (side) anchor?.windowOffset(root.height) ?: 0 else 0
        } else {
            layoutParams.gravity = Gravity.TOP or Gravity.START
            screenArea = currentScreenArea()
            placeFreeform()
        }

        try {
            hostWindowManager?.updateViewLayout(root, layoutParams)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** Resolves [freeformPosition] into layoutParams.x/y for the current screen area. */
    private fun placeFreeform() {
        val area = screenArea
        val root = overlayRoot
        if (area == null || root == null) {
            legacyPixelPosition?.let { (x, y) ->
                layoutParams.x = x
                layoutParams.y = y
            }
            return
        }
        val width = root.width
        val height = root.height
        val legacy = legacyPixelPosition
        if (legacy != null) {
            if (width == 0 || height == 0) {
                // Not measured yet: keep it near the old spot until the first layout.
                val (x, y) = clampOverlayPixels(legacy.first, legacy.second, area, 0, 0)
                layoutParams.x = x
                layoutParams.y = y
                return
            }
            freeformPosition = overlayPosition(legacy.first, legacy.second, area, width, height, OverlayPosition.CENTRE)
            legacyPixelPosition = null
            settingsRepository.savePosition(freeformPosition)
        }
        val (x, y) = overlayPixels(freeformPosition, area, width, height)
        layoutParams.x = x
        layoutParams.y = y
    }

    /**
     * The display below the status bar, in the coordinates the TOP|START overlay
     * window is laid out in. The navigation bar and side cutouts are allowed: the
     * pill may sit there, it just can't leave the screen. The status bar strip is
     * not, unless the pill is an accessibility overlay: app overlays sit under the
     * status bar window, so every touch there goes to the status bar and a pill
     * dragged into it could not be grabbed again.
     */
    @Suppress("DEPRECATION")
    private fun currentScreenArea(): OverlayScreenArea? {
        val wm = windowManager ?: return null
        return runCatching {
            val overStatusBar = layoutParams.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            val statusBar = if (overStatusBar) 0 else statusBarHeightPx()
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val bounds = wm.currentWindowMetrics.bounds
                OverlayScreenArea(bounds.left, bounds.top + statusBar, bounds.right, bounds.bottom)
            } else {
                val real = Point().also { wm.defaultDisplay.getRealSize(it) }
                OverlayScreenArea(0, statusBar, real.x, real.y)
            }
        }.getOrNull()?.takeIf { it.right > it.left && it.bottom > it.top }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        closeDetails()
        // Post on mainHandler rather than overlayRoot: View.post() queues without running
        // if Android Auto / Car Mode detached the overlay view during the transition.
        mainHandler.removeCallbacks(configChangedUpdate)
        mainHandler.post(configChangedUpdate)
    }

    /**
     * Cutout detection used to hang on setOnApplyWindowInsetsListener of the
     * ComposeView itself. Since Compose 1.10 the AndroidComposeView child installs
     * its own OnApplyWindowInsetsListener on its *parent* when it attaches (see
     * InsetsListener.onViewAttachedToWindow), silently replacing ours: cutoutData
     * stayed NONE, so the island still docked to the correct edge via the rotation
     * fallback but rendered as the horizontal pill with the default gap in
     * landscape. This container is the window root; Compose never touches it,
     * and dispatchApplyWindowInsets runs before any listener anyway.
     */
    private class CutoutAwareContainer(
        context: Context,
        /** With the event time of each touch down on the pill. */
        private val onTouchDown: (Long) -> Unit,
        private val onInsets: (View, WindowInsets) -> Unit
    ) : FrameLayout(context) {
        override fun dispatchApplyWindowInsets(insets: WindowInsets): WindowInsets {
            onInsets(this, insets)
            return super.dispatchApplyWindowInsets(insets)
        }

        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) onTouchDown(event.eventTime)
            return super.dispatchTouchEvent(event)
        }
    }

    /** Root of the details card's window: reports touches that land outside it, with their event time. */
    private class OutsideTouchContainer(
        context: Context,
        private val onOutsideTouch: (Long) -> Unit
    ) : FrameLayout(context) {
        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
            if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) {
                onOutsideTouch(event.eventTime)
                return false
            }
            return super.dispatchTouchEvent(event)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(screenStateReceiver)
        closeDetails()
        mainHandler.removeCallbacks(updatePillWindowLater)
        mainHandler.removeCallbacks(composeTimedOut)
        mainHandler.removeCallbacks(configChangedUpdate)
        resetReattachRetry()
        // The id is shared with keeprunning's glucose notification; detach it while keeprunning still holds it.
        val held = tk.glucodata.Notify.keeprunningHoldsGlucoseNotification()
        stopForeground(if (held) STOP_FOREGROUND_DETACH else STOP_FOREGROUND_REMOVE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        pillRecomposer.cancel()
        serviceScope.cancel()
        val root = overlayRoot
        val host = hostWindowManager
        hostWindowManager = null
        if (root != null) {
            try {
                host?.removeView(root)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            overlayRoot = null
            composeView = null
        }
        super.onDestroy()
    }
}
