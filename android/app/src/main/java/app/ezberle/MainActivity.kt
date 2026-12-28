package app.ezberle

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import app.ezberle.databinding.ActivityMainBinding
import app.ezberle.databinding.ItemVideoSourceBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.min

class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var libraryAdapter: LibraryAdapter

    // Top-level navigation: 0 = Kütüphanem (default on launch), 1 = Yenisini üret
    private var activeTab: Int = TAB_LIBRARY
    private var format: String = "mp3"
    private var suppressRepeatCallbacks = false
    private var restoringForm = false

    private val videoItems = mutableListOf<VideoItemController>()
    private var libraryItems: List<LibraryItem> = emptyList()

    // Media3 controller state (connected to PlaybackService for screen-off playback)
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var pendingPlayRequest: Pair<LibraryItem, Boolean>? = null
    private var isOnScreen = false
    private var isPlayerOverlayOpen = false
    private var reopenPlayer = false
    private var isUserSeeking = false
    private var progressLoopJob: Job? = null
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0

    private val easeOut = DecelerateInterpolator(1.6f)
    private val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 0.75f)
    private var speedIndex = 0
    private var askedNotifPermission = false
    private val labels by lazy { TimeUtils.Labels(this) }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startDownloadPipeline()
        } else {
            showError(getString(R.string.error_storage_permission))
        }
    }

    private var importRequest: Pair<List<Uri>, String?>? = null
    private val importPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startPendingImport()
        } else {
            Toast.makeText(this, R.string.error_storage_permission, Toast.LENGTH_LONG).show()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncPlayerUi()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            syncPlayerUi()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncPlayerUi()
            attachVideoSurfaceIfNeeded()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            updateProgressViews()
        }

        override fun onPlayerError(error: PlaybackException) {
            Toast.makeText(this@MainActivity, R.string.player_failed, Toast.LENGTH_LONG).show()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            syncLoopPill()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            syncSpeedPill()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                lastVideoWidth = videoSize.width
                lastVideoHeight = videoSize.height
                fitVideoSurfaceAspect()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeInsets()
        setupBackNavigation()
        setupLibraryList()
        setupSegmentIndicators()
        setupNavigationListeners()
        setupGeneratorListeners()
        setupPlayerListeners()

        applyScreenShape()
        if (savedInstanceState == null || !restoreForm(savedInstanceState)) addVideoCard(animate = false)

        observeDownloadState()
        observeLibraryItems()
        observeImport()
        // After a theme or language change the same intent comes back: it was handled already
        if (savedInstanceState == null) handleIncomingIntent(intent)
        updateTotalDuration()

        // The list comes from a small local file: show it right away
        lifecycleScope.launch(Dispatchers.IO) { LibraryRepository.loadFast(applicationContext) }

        // Everything heavier waits until the first frame is on screen
        Looper.myQueue().addIdleHandler {
            ensureMediaControllerConnected()
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    if (DownloadForegroundService.state.value !is JobState.Running) {
                        MediaEngine.cleanupStaleWorkDirs(applicationContext)
                    }
                    MediaEngine.warmUpBinariesOnly(applicationContext)
                } catch (_: Throwable) {
                }
            }
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    LibraryRepository.syncWithDeviceStorage(applicationContext)
                } catch (_: Throwable) {
                }
            }
            false
        }
    }

    override fun onStart() {
        super.onStart()
        isOnScreen = true
        ensureMediaControllerConnected()
        attachVideoSurfaceIfNeeded()
        syncPlayerUi()
    }

    override fun onStop() {
        isOnScreen = false
        stopProgressLoop()
        // Detach video surface cleanly when screen turns off / app goes to background —
        // ExoPlayer inside PlaybackService keeps playing audio uninterrupted!
        mediaController?.clearVideoSurfaceView(binding.playerVideoSurface)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        stopProgressLoop()
        videoItems.forEach { it.dispose() }
        mediaController?.removeListener(playerListener)
        mediaController?.clearVideoSurfaceView(binding.playerVideoSurface)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        mediaController = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyScreenShape()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, activeTab)
        outState.putString(STATE_FORMAT, format)
        outState.putString(STATE_REPEATS, binding.repeatInput.text.toString())
        outState.putBoolean(STATE_PLAYER, isPlayerOverlayOpen)
        videoItems.forEachIndexed { i, card -> outState.putStringArray("$STATE_CARD$i", card.saveState()) }
    }

    /** Android recreates the screen for a new theme or language; half-filled forms survive that. */
    private fun restoreForm(state: Bundle): Boolean {
        val cards = (0 until MAX_VIDEOS).mapNotNull { state.getStringArray("$STATE_CARD$it") }
        if (cards.isEmpty()) return false
        restoringForm = true
        try {
            cards.forEach { addVideoCard(animate = false).restoreState(it) }
            state.getString(STATE_FORMAT)?.let { setFormat(it) }
            binding.repeatInput.setText(state.getString(STATE_REPEATS))
            setMainTab(state.getInt(STATE_TAB))
            reopenPlayer = state.getBoolean(STATE_PLAYER)
        } finally {
            restoringForm = false
        }
        return true
    }

    private fun clearDownloadTerminalState() {
        if (!restoringForm) DownloadForegroundService.clearTerminalState()
    }

    /** Wide windows keep a readable column; on short ones the player shows art and controls side by side. */
    private fun applyScreenShape() {
        val config = resources.configuration
        val density = resources.displayMetrics.density
        val extraDp = ((config.screenWidthDp - MAX_CONTENT_DP) / 2).coerceAtLeast(0)
        val side = (extraDp * density).toInt()
        binding.mainColumn.setPadding(side, 0, side, 0)

        val sideBySide = config.screenHeightDp < 520 && config.screenWidthDp > config.screenHeightDp
        val overlaySide = ((if (sideBySide) 20 else 20 + extraDp) * density).toInt()
        binding.playerOverlay.setPadding(
            overlaySide, binding.playerOverlay.paddingTop, overlaySide,
            ((if (sideBySide) 8 else 22) * density).toInt()
        )
        binding.playerBody.orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        binding.playerMedia.layoutParams = if (sideBySide) {
            LinearLayout.LayoutParams(0, match, 1f).apply { marginEnd = (20 * density).toInt() }
        } else {
            LinearLayout.LayoutParams(match, 0, 1f).apply {
                topMargin = (14 * density).toInt()
                bottomMargin = topMargin
            }
        }
        binding.playerControlsScroll.layoutParams =
            if (sideBySide) LinearLayout.LayoutParams(0, match, 1.3f) else LinearLayout.LayoutParams(match, wrap)
        val artDp = when {
            config.screenHeightDp < 420 -> 96
            config.screenHeightDp < 640 -> 120
            else -> 184
        }
        val art = (artDp * density).toInt()
        binding.playerArt.layoutParams = binding.playerArt.layoutParams.apply { width = art; height = art }
    }

    private fun applyEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val sys = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            when {
                isPlayerOverlayOpen -> closePlayerOverlay()
                activeTab != TAB_LIBRARY -> setMainTab(TAB_LIBRARY)
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, backCallback)
        syncBackCallback()
    }

    private fun syncBackCallback() {
        backCallback.isEnabled = isPlayerOverlayOpen || activeTab != TAB_LIBRARY
    }

    private fun setupLibraryList() {
        libraryAdapter = LibraryAdapter(
            context = this,
            onItemClick = { item, _ ->
                playLibraryItem(item, openFullPlayer = true)
            },
            onIconClick = { item, _ ->
                val activeUri = mediaController?.currentMediaItem?.mediaId
                if (activeUri == item.uriString && mediaController != null) {
                    togglePlayPause()
                } else {
                    playLibraryItem(item, openFullPlayer = item.isVideo)
                }
            },
            onMoreClick = { item ->
                showLibraryItemMenu(item)
            }
        )
        binding.libraryList.adapter = libraryAdapter
    }

    private fun setupSegmentIndicators() {
        binding.mainTabSegment.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
            val innerW = (container.width - container.paddingLeft - container.paddingRight) / 2
            if (innerW > 0 && binding.mainTabIndicator.layoutParams.width != innerW) {
                binding.mainTabIndicator.layoutParams = binding.mainTabIndicator.layoutParams.apply { width = innerW }
                binding.mainTabIndicator.translationX = if (activeTab == TAB_CREATE) innerW.toFloat() else 0f
            }
        }
        binding.formatSegment.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
            val innerW = (container.width - container.paddingLeft - container.paddingRight) / 2
            if (innerW > 0 && binding.formatIndicator.layoutParams.width != innerW) {
                binding.formatIndicator.layoutParams = binding.formatIndicator.layoutParams.apply { width = innerW }
                binding.formatIndicator.translationX = if (format == "mp4") innerW.toFloat() else 0f
            }
        }
        binding.playerVideoFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            fitVideoSurfaceAspect()
        }
    }

    private fun setupNavigationListeners() {
        binding.tabLibraryBtn.setOnClickListener { setMainTab(TAB_LIBRARY) }
        binding.tabCreateBtn.setOnClickListener { setMainTab(TAB_CREATE) }
        binding.emptyCreateBtn.setOnClickListener { setMainTab(TAB_CREATE) }
        binding.aboutBtn.setOnClickListener { showAbout() }
        binding.tabLibraryBtn.isSelected = true
        binding.formatMp3Btn.isSelected = true
        listOf(
            binding.tabLibraryBtn, binding.tabCreateBtn, binding.emptyCreateBtn, binding.addVideoBtn,
            binding.formatMp3Btn, binding.formatMp4Btn, binding.downloadBtn, binding.repeatMinusBtn,
            binding.repeatPlusBtn, binding.statusActionBtn, binding.aboutBtn, binding.miniPlayPauseBtn,
            binding.miniCloseBtn, binding.playerCollapseBtn, binding.playerMoreBtn, binding.playerPrevBtn,
            binding.playerPlayPauseBtn, binding.playerNextBtn, binding.playerBack15Btn, binding.playerFwd15Btn,
            binding.playerLoopBtn, binding.playerSpeedBtn, binding.playerShareBtn
        ).forEach { announceAsButton(it) }
        binding.libraryProgressBanner.setOnClickListener {
            if (LibraryImporter.state.value !is ImportState.Running) setMainTab(TAB_CREATE)
        }
    }

    /** The controls are plain views; screen readers should still call them buttons. */
    private fun announceAsButton(view: View) {
        ViewCompat.setAccessibilityDelegate(view, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Button::class.java.name
            }
        })
    }

    private fun showAbout() {
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        AlertDialog.Builder(this)
            .setTitle(R.string.app_name)
            .setMessage(getString(R.string.about_message, version))
            .setPositiveButton(R.string.action_close, null)
            .setNeutralButton(R.string.about_updates) { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL)))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, R.string.no_browser, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun setMainTab(tab: Int) {
        if (activeTab == tab) return
        activeTab = tab
        val isCreate = tab == TAB_CREATE
        animateSegmentPill(
            indicator = binding.mainTabIndicator,
            first = binding.tabLibraryBtn,
            second = binding.tabCreateBtn,
            secondSelected = isCreate
        )
        if (isCreate) {
            binding.libraryPage.visibility = View.GONE
            binding.libraryProgressBanner.visibility = View.GONE
            showSmooth(binding.createPage)
        } else {
            binding.createPage.visibility = View.GONE
            showSmooth(binding.libraryPage)
            updateLibraryBanner()
        }
        syncBackCallback()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(PlaybackService.EXTRA_OPEN_PLAYER, false)) {
            intent.removeExtra(PlaybackService.EXTRA_OPEN_PLAYER)
            if (mediaController?.currentMediaItem != null) {
                openPlayerOverlay()
            } else {
                reopenPlayer = true
                ensureMediaControllerConnected()
            }
            return
        }

        val media = LibraryImporter.sharedMedia(intent)
        if (media.isNotEmpty()) {
            confirmImport(media, intent.getStringExtra(LibraryImporter.EXTRA_LIBRARY))
            return
        }

        if (intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            val url = TimeUtils.extractYoutubeUrl(shared) ?: shared?.trim()
            if (!url.isNullOrBlank()) {
                setMainTab(TAB_CREATE)
                val target = videoItems.firstOrNull { it.getRawUrl().isBlank() }
                    ?: if (videoItems.size < MAX_VIDEOS) addVideoCard(animate = true) else videoItems.last()
                target.setUrl(url)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Media3 Playback Controller (Background & Screen-Off Ready)
    // -------------------------------------------------------------------------

    private fun ensureMediaControllerConnected() {
        if (mediaController?.isConnected == true || controllerFuture?.isDone == false) return
        mediaController?.removeListener(playerListener)
        mediaController = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) {
                    if (mediaController === controller) {
                        controller.removeListener(playerListener)
                        mediaController = null
                        controllerFuture = null
                        syncPlayerUi()
                        syncLoopPill()
                        syncSpeedPill()
                    }
                }
            })
            .buildAsync()
        controllerFuture = future
        future.addListener(
            {
                if (isDestroyed || controllerFuture !== future) return@addListener
                try {
                    val controller = future.get()
                    if (!controller.isConnected) {
                        MediaController.releaseFuture(future)
                        controllerFuture = null
                        return@addListener
                    }
                    mediaController = controller
                    controller.addListener(playerListener)
                    val vs = controller.videoSize
                    if (vs.width > 0 && vs.height > 0) {
                        lastVideoWidth = vs.width
                        lastVideoHeight = vs.height
                    }
                    pendingPlayRequest?.let { (item, openFull) ->
                        pendingPlayRequest = null
                        startPlaybackOnController(controller, item, openFull)
                    }
                    if (reopenPlayer && controller.currentMediaItem != null) openPlayerOverlay()
                    reopenPlayer = false
                    syncPlayerUi()
                    syncLoopPill()
                    syncSpeedPill()
                    attachVideoSurfaceIfNeeded()
                } catch (_: Throwable) {
                    if (controllerFuture === future) controllerFuture = null
                }
            },
            ContextCompat.getMainExecutor(this)
        )
    }

    private fun requestNotificationPermissionOnce() {
        if (askedNotifPermission) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                askedNotifPermission = true
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun playLibraryItem(item: LibraryItem, openFullPlayer: Boolean) {
        requestNotificationPermissionOnce()
        val controller = mediaController?.takeIf { it.isConnected }
        if (controller == null) {
            pendingPlayRequest = item to openFullPlayer
            ensureMediaControllerConnected()
            return
        }
        startPlaybackOnController(controller, item, openFullPlayer)
    }

    private fun startPlaybackOnController(
        controller: MediaController,
        target: LibraryItem,
        openFullPlayer: Boolean
    ) {
        // If already loaded, just resume or open player
        if (controller.currentMediaItem?.mediaId == target.uriString) {
            if (!controller.isPlaying) {
                if (controller.playbackState == Player.STATE_ENDED) {
                    controller.seekTo(0L)
                }
                controller.play()
            }
            if (openFullPlayer) openPlayerOverlay()
            syncPlayerUi()
            return
        }

        val queue = if (libraryItems.any { it.uriString == target.uriString }) {
            libraryItems
        } else {
            listOf(target) + libraryItems
        }

        val mediaList = queue.map { buildMediaItem(it) }
        val startIndex = queue.indexOfFirst { it.uriString == target.uriString }.coerceAtLeast(0)
        val resumeMs = if (target.lastPositionMs > 3_000L) target.lastPositionMs else 0L

        lastVideoWidth = 0
        lastVideoHeight = 0
        controller.setMediaItems(mediaList, startIndex, resumeMs)
        controller.prepare()
        controller.play()

        if (openFullPlayer) {
            openPlayerOverlay()
        }
        syncPlayerUi()
        attachVideoSurfaceIfNeeded()
    }

    private fun buildMediaItem(item: LibraryItem): MediaItem {
        val subtitle = buildString {
            append(getString(if (item.isVideo) R.string.media_video else R.string.media_audio))
            if (item.repeats > 1) append(" · ${item.repeats}x")
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(getString(R.string.app_name))
            .setSubtitle(subtitle)
            .build()
        return MediaItem.Builder()
            .setMediaId(item.uriString)
            .setUri(Uri.parse(item.uriString))
            .setMediaMetadata(metadata)
            .build()
    }

    private fun currentLibraryItem(): LibraryItem? {
        val uri = mediaController?.currentMediaItem?.mediaId ?: return null
        return libraryItems.firstOrNull { it.uriString == uri }
    }

    private fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
        } else {
            if (controller.playbackState == Player.STATE_ENDED) {
                controller.seekTo(0L)
            }
            controller.play()
        }
    }

    private fun stopAndDismissPlayer() {
        val controller = mediaController ?: return
        val activeUri = controller.currentMediaItem?.mediaId
        val pos = controller.currentPosition
        if (!activeUri.isNullOrBlank() && pos > 0L) {
            lifecycleScope.launch(Dispatchers.IO) {
                LibraryRepository.updateLastPosition(applicationContext, activeUri, pos)
            }
        }
        controller.clearVideoSurfaceView(binding.playerVideoSurface)
        controller.stop()
        controller.clearMediaItems()
        if (isPlayerOverlayOpen) closePlayerOverlay()
        syncPlayerUi()
    }

    private fun openPlayerOverlay() {
        if (isPlayerOverlayOpen) return
        isPlayerOverlayOpen = true
        syncBackCallback()
        binding.playerOverlay.animate().cancel()
        binding.playerOverlay.alpha = 0f
        binding.playerOverlay.translationY = 28f * resources.displayMetrics.density
        binding.playerOverlay.visibility = View.VISIBLE
        binding.playerOverlay.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(170L)
            .setInterpolator(easeOut)
            .start()
        syncPlayerUi()
        attachVideoSurfaceIfNeeded()
    }

    private fun closePlayerOverlay() {
        if (!isPlayerOverlayOpen) return
        isPlayerOverlayOpen = false
        syncBackCallback()
        mediaController?.clearVideoSurfaceView(binding.playerVideoSurface)
        binding.playerOverlay.animate().cancel()
        binding.playerOverlay.animate()
            .alpha(0f)
            .translationY(24f * resources.displayMetrics.density)
            .setDuration(130L)
            .setInterpolator(easeOut)
            .withEndAction {
                binding.playerOverlay.visibility = View.GONE
                binding.playerOverlay.alpha = 1f
                binding.playerOverlay.translationY = 0f
            }
            .start()
    }

    private fun attachVideoSurfaceIfNeeded() {
        val controller = mediaController ?: return
        val item = currentLibraryItem()
        if (isOnScreen && isPlayerOverlayOpen && item?.isVideo == true) {
            binding.playerAudioArtWrap.visibility = View.GONE
            binding.playerVideoWrap.visibility = View.VISIBLE
            controller.setVideoSurfaceView(binding.playerVideoSurface)
            fitVideoSurfaceAspect()
        } else {
            controller.clearVideoSurfaceView(binding.playerVideoSurface)
            binding.playerVideoWrap.visibility = View.GONE
            binding.playerAudioArtWrap.visibility = View.VISIBLE
        }
    }

    private fun fitVideoSurfaceAspect() {
        val containerW = binding.playerVideoFrame.width
        val containerH = binding.playerVideoFrame.height
        if (containerW <= 0 || containerH <= 0) return

        if (lastVideoWidth <= 0 || lastVideoHeight <= 0) {
            val vs = mediaController?.videoSize
            if (vs != null && vs.width > 0 && vs.height > 0) {
                lastVideoWidth = vs.width
                lastVideoHeight = vs.height
            }
        }
        val vw = if (lastVideoWidth > 0) lastVideoWidth else 16
        val vh = if (lastVideoHeight > 0) lastVideoHeight else 9
        val scale = min(containerW.toFloat() / vw.toFloat(), containerH.toFloat() / vh.toFloat())
        val targetW = (vw * scale).toInt().coerceAtLeast(1)
        val targetH = (vh * scale).toInt().coerceAtLeast(1)

        val lp = binding.playerVideoSurface.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            binding.playerVideoSurface.layoutParams = lp
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPlayerListeners() {
        binding.miniPlayerCard.setOnClickListener { openPlayerOverlay() }
        binding.miniPlayPauseBtn.setOnClickListener { togglePlayPause() }
        binding.miniCloseBtn.setOnClickListener { stopAndDismissPlayer() }

        binding.playerCollapseBtn.setOnClickListener { closePlayerOverlay() }
        binding.playerMoreBtn.setOnClickListener {
            currentLibraryItem()?.let { showLibraryItemMenu(it) }
        }

        binding.playerPlayPauseBtn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(70L).setInterpolator(easeOut).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(100L).setInterpolator(easeOut).start()
            }
            false
        }
        binding.playerPlayPauseBtn.setOnClickListener { togglePlayPause() }

        binding.playerPrevBtn.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.currentPosition > 4_000L) {
                c.seekTo(0L)
            } else if (c.hasPreviousMediaItem()) {
                c.seekToPreviousMediaItem()
            } else {
                c.seekTo(0L)
            }
        }
        binding.playerNextBtn.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.hasNextMediaItem()) {
                c.seekToNextMediaItem()
            }
        }
        binding.playerBack15Btn.setOnClickListener { mediaController?.seekBack() }
        binding.playerFwd15Btn.setOnClickListener { mediaController?.seekForward() }

        binding.playerLoopBtn.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            c.repeatMode = if (c.repeatMode == Player.REPEAT_MODE_ONE) {
                Player.REPEAT_MODE_OFF
            } else {
                Player.REPEAT_MODE_ONE
            }
            syncLoopPill()
        }

        syncSpeedPill()
        binding.playerSpeedBtn.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            speedIndex = (speedIndex + 1) % speeds.size
            c.playbackParameters = PlaybackParameters(speeds[speedIndex])
            syncSpeedPill()
        }

        binding.playerShareBtn.setOnClickListener {
            currentLibraryItem()?.let { shareLibraryItem(it) }
        }

        binding.playerSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = mediaController?.duration ?: return
                if (dur > 0L) {
                    val targetMs = (dur * progress) / 1000L
                    binding.playerElapsedText.text = TimeUtils.formatClock(targetMs / 1000L)
                }
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val c = mediaController
                val dur = c?.duration ?: 0L
                val prog = seekBar?.progress ?: 0
                if (c != null && dur > 0L) {
                    c.seekTo((dur * prog) / 1000L)
                }
                isUserSeeking = false
            }
        })
    }

    private fun syncLoopPill() {
        val isLoopOne = mediaController?.repeatMode == Player.REPEAT_MODE_ONE
        binding.playerLoopBtn.text = getString(
            if (isLoopOne) R.string.player_loop_on else R.string.player_loop_off
        )
        binding.playerLoopBtn.setBackgroundResource(
            if (isLoopOne) R.drawable.bg_pill_active else R.drawable.bg_pill
        )
        binding.playerLoopBtn.setTextColor(
            ContextCompat.getColor(this, if (isLoopOne) R.color.rose_primary else R.color.ink_secondary)
        )
    }

    private fun syncSpeedPill() {
        val currentSpeed = mediaController?.playbackParameters?.speed ?: 1.0f
        val matched = speeds.indexOfFirst { abs(it - currentSpeed) < 0.01f }
        speedIndex = if (matched >= 0) matched else 0
        val spd = if (matched >= 0) speeds[matched] else currentSpeed
        val label = "${TimeUtils.formatDecimal(spd.toDouble(), 2, labels.locale)}x"
        binding.playerSpeedBtn.text = label
        binding.playerSpeedBtn.contentDescription = getString(R.string.player_speed, label)
        val active = abs(spd - 1.0f) >= 0.01f
        binding.playerSpeedBtn.setBackgroundResource(
            if (active) R.drawable.bg_pill_active else R.drawable.bg_pill
        )
        binding.playerSpeedBtn.setTextColor(
            ContextCompat.getColor(this, if (active) R.color.rose_primary else R.color.ink_secondary)
        )
    }

    private fun syncPlayerUi() {
        val controller = mediaController
        val activeMedia = controller?.currentMediaItem
        val hasMedia = activeMedia != null && controller.playbackState != Player.STATE_IDLE
        val isPlaying = controller?.isPlaying == true
        if (isPlaying && isOnScreen) startProgressLoop() else stopProgressLoop()

        libraryAdapter.updatePlaybackState(if (hasMedia) activeMedia?.mediaId else null, isPlaying)

        if (!hasMedia) {
            binding.miniPlayerCard.visibility = View.GONE
            if (isPlayerOverlayOpen) closePlayerOverlay()
            return
        }

        val item = currentLibraryItem()
        val title = item?.title
            ?: activeMedia?.mediaMetadata?.title?.toString()
            ?: getString(R.string.default_title)
        val isVideo = item?.isVideo == true

        // Mini-player update
        if (binding.miniPlayerCard.visibility != View.VISIBLE) {
            showSmooth(binding.miniPlayerCard)
        }
        binding.miniTitle.text = title
        binding.miniIconWrap.setBackgroundResource(if (isVideo) R.drawable.bg_circle_sage else R.drawable.bg_circle_blush)
        binding.miniIcon.setImageResource(if (isVideo) R.drawable.ic_video else R.drawable.ic_audio)
        val playPause = getString(if (isPlaying) R.string.action_pause else R.string.action_play)
        binding.miniPlayPauseBtn.contentDescription = playPause
        binding.playerPlayPauseBtn.contentDescription = playPause
        binding.miniPlayPauseIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)

        // Full player update
        binding.playerTitle.text = title
        binding.playerPlayPauseIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        if (isVideo) {
            binding.playerFormatBadge.text = "MP4"
            binding.playerFormatBadge.setBackgroundResource(R.drawable.bg_badge_mp4)
            binding.playerFormatBadge.setTextColor(ContextCompat.getColor(this, R.color.sage))
        } else {
            binding.playerFormatBadge.text = "MP3"
            binding.playerFormatBadge.setBackgroundResource(R.drawable.bg_badge_mp3)
            binding.playerFormatBadge.setTextColor(ContextCompat.getColor(this, R.color.rose_primary))
        }

        val metaParts = mutableListOf<String>()
        if (item != null) {
            if (item.repeats > 1) metaParts.add(resources.getQuantityString(R.plurals.repeat_count, item.repeats, item.repeats))
            if (item.sizeBytes > 0L) metaParts.add(TimeUtils.formatSize(item.sizeBytes, labels.locale))
        }
        binding.playerMeta.text = metaParts.joinToString(" · ")
        binding.playerMeta.visibility = if (metaParts.isEmpty()) View.GONE else View.VISIBLE

        updateProgressViews()
    }

    private fun startProgressLoop() {
        if (progressLoopJob?.isActive == true) return
        progressLoopJob = lifecycleScope.launch {
            while (isActive) {
                updateProgressViews()
                delay(500L)
            }
        }
    }

    private fun stopProgressLoop() {
        progressLoopJob?.cancel()
        progressLoopJob = null
    }

    private fun updateProgressViews() {
        val c = mediaController ?: return
        if (c.currentMediaItem == null || c.playbackState == Player.STATE_IDLE) return
        val dur = c.duration.coerceAtLeast(0L)
        val pos = c.currentPosition.coerceAtLeast(0L)
        val frac = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0

        binding.miniProgressBar.progress = frac
        val elapsedStr = TimeUtils.formatClock(pos / 1000L)
        val totalStr = if (dur > 0L) TimeUtils.formatClock(dur / 1000L) else "—"
        val status = getString(if (c.isPlaying) R.string.player_playing else R.string.player_paused)
        binding.miniSubtitle.text = "$elapsedStr / $totalStr · $status"

        if (isPlayerOverlayOpen && !isUserSeeking) {
            binding.playerSeekBar.progress = frac
            binding.playerElapsedText.text = elapsedStr
            binding.playerTotalText.text = totalStr
        }
    }

    private fun showLibraryItemMenu(item: LibraryItem) {
        val options = arrayOf(
            getString(R.string.action_play),
            getString(R.string.action_rename),
            getString(R.string.action_share),
            getString(R.string.action_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> playLibraryItem(item, openFullPlayer = true)
                    1 -> showRenameDialog(item)
                    2 -> shareLibraryItem(item)
                    3 -> confirmDeleteItem(item)
                }
            }
            .show()
    }

    private fun showRenameDialog(item: LibraryItem) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            filters = arrayOf(InputFilter.LengthFilter(120))
            setText(item.title)
            setSelectAllOnFocus(true)
        }
        val side = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(side, side / 2, side, 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.action_rename)
            .setView(box)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val newTitle = input.text.toString().trim()
                if (newTitle.isNotEmpty() && newTitle != item.title) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        LibraryRepository.renameItem(applicationContext, item, newTitle)
                    }
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        val saveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        input.addTextChangedListener(simpleWatcher { saveBtn.isEnabled = input.text.isNotBlank() })
        input.requestFocus()
    }

    private fun confirmDeleteItem(item: LibraryItem) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_title)
            .setMessage(getString(R.string.delete_message, item.title))
            .setPositiveButton(R.string.action_delete) { _, _ ->
                if (mediaController?.currentMediaItem?.mediaId == item.uriString) {
                    stopAndDismissPlayer()
                }
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) { LibraryRepository.deleteItem(applicationContext, item) }
                    if (!deleted) Toast.makeText(this@MainActivity, R.string.delete_failed, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun shareLibraryItem(item: LibraryItem) {
        try {
            val uri = Uri.parse(item.uriString)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = item.mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, getString(R.string.action_share)))
        } catch (_: Throwable) {
            Toast.makeText(this, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeLibraryItems() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LibraryRepository.items.collect { list ->
                    libraryItems = list
                    libraryAdapter.submitList(list)
                    val empty = list.isEmpty()
                    binding.libraryEmptyState.visibility = if (empty) View.VISIBLE else View.GONE
                    binding.libraryList.visibility = if (empty) View.GONE else View.VISIBLE
                    syncPlayerUi()
                    if (isPlayerOverlayOpen) attachVideoSurfaceIfNeeded()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Unified Generator ("Yenisini üret"): 1..10 Video Cards + Drag-to-Reorder
    // -------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGeneratorListeners() {
        binding.addVideoBtn.setOnClickListener {
            if (videoItems.size >= MAX_VIDEOS) {
                Toast.makeText(this, getString(R.string.max_videos, MAX_VIDEOS), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            clearDownloadTerminalState()
            addVideoCard(animate = true)
            updateTotalDuration()
        }

        binding.formatMp3Btn.setOnClickListener { setFormat("mp3") }
        binding.formatMp4Btn.setOnClickListener { setFormat("mp4") }

        binding.repeatInput.addTextChangedListener(simpleWatcher {
            if (suppressRepeatCallbacks) return@simpleWatcher
            clearDownloadTerminalState()
            val raw = binding.repeatInput.text?.toString()?.trim().orEmpty()
            val num = raw.toIntOrNull()
            if (num != null && num > 500) {
                suppressRepeatCallbacks = true
                binding.repeatInput.setText("500")
                binding.repeatInput.setSelection(3)
                suppressRepeatCallbacks = false
            }
            updateStepperButtonsState()
            updateTotalDuration()
        })

        binding.repeatInput.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val clamped = (binding.repeatInput.text?.toString()?.trim()?.toIntOrNull() ?: 1).coerceIn(1, 500)
                setRepeatValue(clamped)
            }
        }

        setupRepeatStepper(binding.repeatMinusBtn, delta = -1)
        setupRepeatStepper(binding.repeatPlusBtn, delta = +1)
        updateStepperButtonsState()

        binding.downloadBtn.setOnTouchListener { v, ev ->
            if (!v.isEnabled) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.982f).scaleY(0.982f).setDuration(75L).setInterpolator(easeOut).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110L).setInterpolator(easeOut).start()
            }
            false
        }

        binding.downloadBtn.setOnClickListener {
            if (DownloadForegroundService.state.value is JobState.Running) return@setOnClickListener
            videoItems.forEach { it.normalizeRange() }
            validateAndLaunchDownload()
        }
    }

    private fun addVideoCard(animate: Boolean = false): VideoItemController {
        val itemBinding = ItemVideoSourceBinding.inflate(
            LayoutInflater.from(this),
            binding.videoListContainer,
            false
        )
        val controller = VideoItemController(itemBinding)
        videoItems.add(controller)
        binding.videoListContainer.addView(itemBinding.root)
        refreshVideoCardHeaders()
        if (animate) showSmooth(itemBinding.root)
        return controller
    }

    private fun removeVideoCard(controller: VideoItemController) {
        clearDownloadTerminalState()
        if (videoItems.size <= 1) {
            controller.clearContent()
            return
        }
        controller.dispose()
        videoItems.remove(controller)
        binding.videoListContainer.removeView(controller.itemBinding.root)
        refreshVideoCardHeaders()
        updateTotalDuration()
    }

    private fun refreshVideoCardHeaders() {
        val isMulti = videoItems.size > 1
        videoItems.forEachIndexed { idx, ctrl ->
            ctrl.itemBinding.itemLabel.text = if (isMulti) {
                getString(R.string.video_number, idx + 1)
            } else {
                getString(R.string.youtube_link)
            }
            ctrl.itemBinding.itemDragHandle.visibility = if (isMulti) View.VISIBLE else View.GONE
            ctrl.itemBinding.itemRemoveBtn.visibility = View.VISIBLE
            ctrl.itemBinding.itemModeFullBtn.text = getString(
                if (isMulti || resources.configuration.fontScale > 1.3f) R.string.mode_full_short else R.string.mode_full
            )
        }
        binding.addVideoBtn.visibility = if (videoItems.size < MAX_VIDEOS) View.VISIBLE else View.GONE
        binding.repeatLabel.setText(if (isMulti) R.string.label_repeats_multi else R.string.label_repeats)
    }

    /**
     * Pure-framework silky drag-to-reorder on the unified LinearLayout container.
     * Dragging initiates only from the ≡ handle so scrolling and text editing remain effortless.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragReorder(controller: VideoItemController) {
        val handle = controller.itemBinding.itemDragHandle
        val card = controller.itemBinding.root
        val container = binding.videoListContainer
        val density = resources.displayMetrics.density
        val liftElevation = 10f * density
        val edgeZonePx = 64f * density

        var dragging = false
        var startRawY = 0f

        handle.setOnTouchListener { v, ev ->
            if (videoItems.size <= 1) return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    startRawY = ev.rawY
                    binding.createPage.requestDisallowInterceptTouchEvent(true)
                    v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    card.setBackgroundResource(R.drawable.bg_drag_card_active)
                    card.elevation = liftElevation
                    card.translationZ = liftElevation
                    card.animate().scaleX(1.018f).scaleY(1.018f).setDuration(100L).setInterpolator(easeOut).start()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val dy = ev.rawY - startRawY
                    card.translationY = dy

                    val currentIndex = videoItems.indexOf(controller)
                    if (currentIndex >= 0) {
                        val draggedCenter = card.top + card.translationY + card.height * 0.5f

                        // Check swap upward
                        if (currentIndex > 0) {
                            val prevView = container.getChildAt(currentIndex - 1)
                            val prevCenter = prevView.top + prevView.height * 0.5f
                            if (draggedCenter < prevCenter) {
                                val stepPx = prevView.height + getBottomMargin(prevView)
                                swapCards(currentIndex, currentIndex - 1, displacedOffset = -stepPx.toFloat())
                                startRawY -= stepPx
                                card.translationY = ev.rawY - startRawY
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }

                        // Check swap downward
                        val idxAfterUp = videoItems.indexOf(controller)
                        if (idxAfterUp in 0 until videoItems.lastIndex) {
                            val nextView = container.getChildAt(idxAfterUp + 1)
                            val nextCenter = nextView.top + nextView.height * 0.5f
                            if (draggedCenter > nextCenter) {
                                val stepPx = nextView.height + getBottomMargin(nextView)
                                swapCards(idxAfterUp, idxAfterUp + 1, displacedOffset = stepPx.toFloat())
                                startRawY += stepPx
                                card.translationY = ev.rawY - startRawY
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                    }

                    // Gentle auto-scroll near ScrollView edges
                    val scrollLoc = IntArray(2)
                    binding.createPage.getLocationOnScreen(scrollLoc)
                    val relY = ev.rawY - scrollLoc[1]
                    if (relY < edgeZonePx) {
                        binding.createPage.smoothScrollBy(0, (-12f * density).toInt())
                    } else if (relY > binding.createPage.height - edgeZonePx) {
                        binding.createPage.smoothScrollBy(0, (12f * density).toInt())
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return@setOnTouchListener false
                    dragging = false
                    binding.createPage.requestDisallowInterceptTouchEvent(false)
                    card.animate()
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(140L)
                        .setInterpolator(easeOut)
                        .withEndAction {
                            card.setBackgroundResource(R.drawable.bg_multi_item)
                            card.elevation = 0f
                            card.translationZ = 0f
                        }
                        .start()
                    clearDownloadTerminalState()
                    true
                }

                else -> false
            }
        }
    }

    private fun swapCards(fromIndex: Int, toIndex: Int, displacedOffset: Float) {
        val container = binding.videoListContainer
        val movedCtrl = videoItems.removeAt(fromIndex)
        videoItems.add(toIndex, movedCtrl)

        val displacedView = container.getChildAt(toIndex)
        val movedView = container.getChildAt(fromIndex)
        container.removeViewAt(fromIndex)
        container.addView(movedView, toIndex)

        displacedView.translationY = displacedOffset
        displacedView.animate()
            .translationY(0f)
            .setDuration(140L)
            .setInterpolator(easeOut)
            .start()

        refreshVideoCardHeaders()
    }

    private fun getBottomMargin(view: View): Int {
        return (view.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
    }

    private fun readClipboardUrl(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (clipText.isNullOrBlank()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            return null
        }
        return TimeUtils.extractYoutubeUrl(clipText) ?: clipText
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupRepeatStepper(button: View, delta: Int) {
        var holdJob: Job? = null
        button.setOnClickListener { adjustRepeat(delta) } // screen readers and keyboards; touch is handled below
        button.setOnTouchListener { v, ev ->
            if (!v.isEnabled && ev.actionMasked == MotionEvent.ACTION_DOWN) return@setOnTouchListener true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.90f).scaleY(0.90f).setDuration(65L).setInterpolator(easeOut).start()
                    adjustRepeat(delta)
                    holdJob?.cancel()
                    holdJob = lifecycleScope.launch {
                        delay(420L)
                        while (true) {
                            adjustRepeat(delta)
                            delay(85L)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdJob?.cancel()
                    holdJob = null
                    v.animate().scaleX(1f).scaleY(1f).setDuration(95L).setInterpolator(easeOut).start()
                    true
                }
                else -> false
            }
        }
    }

    private fun adjustRepeat(delta: Int) {
        val current = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull() ?: 1
        val next = (current + delta).coerceIn(1, 500)
        if (next != current) setRepeatValue(next)
    }

    private fun setRepeatValue(value: Int) {
        val clamped = value.coerceIn(1, 500)
        suppressRepeatCallbacks = true
        val str = clamped.toString()
        binding.repeatInput.setText(str)
        binding.repeatInput.setSelection(str.length)
        suppressRepeatCallbacks = false
        clearDownloadTerminalState()
        updateStepperButtonsState()
        updateTotalDuration()
    }

    private fun updateStepperButtonsState() {
        val current = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull() ?: 1
        val canDec = current > 1
        val canInc = current < 500
        binding.repeatMinusBtn.isEnabled = canDec
        binding.repeatMinusBtn.alpha = if (canDec) 1f else 0.32f
        binding.repeatPlusBtn.isEnabled = canInc
        binding.repeatPlusBtn.alpha = if (canInc) 1f else 0.32f
    }

    private fun setFormat(newFormat: String) {
        if (format == newFormat) return
        clearDownloadTerminalState()
        format = newFormat
        animateSegmentPill(
            indicator = binding.formatIndicator,
            first = binding.formatMp3Btn,
            second = binding.formatMp4Btn,
            secondSelected = newFormat == "mp4"
        )
    }

    private fun animateSegmentPill(
        indicator: View,
        first: TextView,
        second: TextView,
        secondSelected: Boolean
    ) {
        indicator.animate().cancel()
        // Before the first layout the width is unknown; the layout listener places the pill then
        if (indicator.width > 0) {
            indicator.animate()
                .translationX(if (secondSelected) indicator.width.toFloat() else 0f)
                .setDuration(140L)
                .setInterpolator(easeOut)
                .start()
        }

        first.isSelected = !secondSelected
        second.isSelected = secondSelected
        val activeColor = ContextCompat.getColor(this, R.color.rose_primary)
        val secondary = ContextCompat.getColor(this, R.color.ink_secondary)
        if (!secondSelected) {
            first.setTextColor(activeColor)
            first.setTypeface(null, Typeface.BOLD)
            second.setTextColor(secondary)
            second.setTypeface(null, Typeface.NORMAL)
        } else {
            second.setTextColor(activeColor)
            second.setTypeface(null, Typeface.BOLD)
            first.setTextColor(secondary)
            first.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun getOnePassSeconds(): Long? {
        var sum = 0L
        var anyValid = false
        for (item in videoItems) {
            val sec = item.getClipSeconds()
            if (sec != null && sec > 0L) {
                sum += sec
                anyValid = true
            }
        }
        return if (anyValid && sum > 0L) sum else null
    }

    private fun updateTotalDuration() {
        val onePass = getOnePassSeconds()
        val repeats = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull()
        val formatted = if (onePass != null && repeats != null && repeats >= 1) {
            TimeUtils.formatTotalDuration(onePass * repeats, labels)
        } else {
            null
        }
        binding.totalDurationText.contentDescription =
            getString(R.string.total_duration, formatted ?: getString(R.string.dash))
        if (formatted == null) {
            binding.totalDurationText.text = getString(R.string.dash)
            binding.totalDurationText.setTextColor(ContextCompat.getColor(this, R.color.ink_muted))
        } else {
            binding.totalDurationText.text = formatted
            binding.totalDurationText.setTextColor(ContextCompat.getColor(this, R.color.ink))
        }
    }

    private fun collectValidatedSources(): List<VideoSourceSpec>? {
        val isMulti = videoItems.size > 1
        val specs = mutableListOf<VideoSourceSpec>()
        for ((idx, item) in videoItems.withIndex()) {
            fun fail(message: String): List<VideoSourceSpec>? {
                showError(if (isMulti) getString(R.string.error_for_video, idx + 1, message) else message)
                return null
            }
            val url = TimeUtils.extractYoutubeUrl(item.getRawUrl())
            if (url == null) {
                item.itemBinding.itemUrlInput.requestFocus()
                return fail(getString(R.string.error_link))
            }
            val isRange = item.itemMode == "range"
            var startSec = 0L
            var endSec = 0L
            if (isRange) {
                val s = TimeUtils.parseClockLenient(item.itemBinding.itemStartInput.text?.toString())
                val e = TimeUtils.parseClockLenient(item.itemBinding.itemEndInput.text?.toString())
                if (s == null || e == null) {
                    return fail(getString(R.string.error_range_format))
                }
                if (e <= s) {
                    return fail(getString(R.string.error_range_order))
                }
                val dur = item.durationSec
                if (dur != null && e > dur) {
                    return fail(getString(R.string.error_range_length, TimeUtils.formatClock(dur)))
                }
                startSec = s
                endSec = e
            }
            specs.add(
                VideoSourceSpec(
                    url = url,
                    isRange = isRange,
                    startSec = startSec,
                    endSec = endSec
                )
            )
        }
        return specs
    }

    private fun validateAndLaunchDownload() {
        val repeats = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull()
        if (repeats == null || repeats !in 1..500) {
            showError(getString(R.string.error_repeats, 500))
            binding.repeatInput.requestFocus()
            return
        }
        if (collectValidatedSources() == null) return

        requestNotificationPermissionOnce()

        if (hasLegacyStorageAccess()) {
            startDownloadPipeline()
        } else {
            legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun startDownloadPipeline() {
        val sources = collectValidatedSources() ?: return
        val repeats = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull() ?: 1
        binding.downloadBtn.isEnabled = false

        val serviceIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = DownloadForegroundService.ACTION_START
            putExtra(DownloadForegroundService.EXTRA_URLS, sources.map { it.url }.toTypedArray())
            putExtra(DownloadForegroundService.EXTRA_IS_RANGES, sources.map { it.isRange }.toBooleanArray())
            putExtra(DownloadForegroundService.EXTRA_STARTS, sources.map { it.startSec }.toLongArray())
            putExtra(DownloadForegroundService.EXTRA_ENDS, sources.map { it.endSec }.toLongArray())
            putExtra(DownloadForegroundService.EXTRA_REPEATS, repeats)
            putExtra(DownloadForegroundService.EXTRA_FORMAT, format)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun observeDownloadState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadForegroundService.state.collect { st ->
                    renderDownloadState(st)
                    updateLibraryBanner()
                }
            }
        }
    }

    /** One strip above the library for whatever runs in the background: an import or a download. */
    private fun updateLibraryBanner() {
        val importing = LibraryImporter.state.value as? ImportState.Running
        val download = DownloadForegroundService.state.value as? JobState.Running
        if (activeTab != TAB_LIBRARY || (importing == null && download == null)) {
            binding.libraryProgressBanner.visibility = View.GONE
            return
        }
        val pct = if (importing != null) (importing.index - 1) * 100 / importing.total else download!!.progressPct
        binding.libraryProgressText.text =
            importing?.let { getString(R.string.import_running, it.index, it.total) } ?: download?.statusText
        binding.libraryProgressHint.setText(if (importing != null) R.string.import_hint else R.string.download_bg_hint)
        binding.libraryProgressBanner.isClickable = importing == null
        binding.libraryProgressPct.text = if (pct < 0) "" else getString(R.string.percent, pct)
        binding.libraryProgressBar.isIndeterminate = pct < 0
        if (pct >= 0) binding.libraryProgressBar.setProgress(pct, true)
        binding.libraryProgressBanner.visibility = View.VISIBLE
    }

    private fun confirmImport(media: List<Uri>, libraryJson: String?) {
        setMainTab(TAB_LIBRARY)
        if (LibraryImporter.state.value is ImportState.Running) {
            Toast.makeText(this, R.string.import_busy, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.import_title)
            .setMessage(resources.getQuantityString(R.plurals.import_message, media.size, media.size))
            .setPositiveButton(R.string.action_add) { _, _ ->
                importRequest = media to libraryJson
                if (hasLegacyStorageAccess()) {
                    startPendingImport()
                } else {
                    importPermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun startPendingImport() {
        val pending = importRequest
        importRequest = null
        if (pending != null && !LibraryImporter.start(this, pending.first, pending.second)) {
            Toast.makeText(this, R.string.import_busy, Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeImport() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LibraryImporter.state.collect { st ->
                    updateLibraryBanner()
                    if (st !is ImportState.Done) return@collect
                    LibraryImporter.clearResult()
                    val parts = mutableListOf(resources.getQuantityString(R.plurals.import_done, st.added, st.added))
                    if (st.failed > 0) {
                        parts.add(resources.getQuantityString(R.plurals.import_failed, st.failed, st.failed))
                    }
                    Toast.makeText(this@MainActivity, parts.joinToString(", "), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Only Android 9 and older ask before an app writes to Downloads. */
    private fun hasLegacyStorageAccess() = Build.VERSION.SDK_INT > Build.VERSION_CODES.P ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
        PackageManager.PERMISSION_GRANTED

    private fun renderDownloadState(st: JobState) {
        when (st) {
            is JobState.Idle -> {
                binding.downloadBtn.isEnabled = true
                binding.downloadBtn.alpha = 1f
                binding.downloadBtn.setBackgroundResource(R.drawable.bg_primary_btn)
                binding.downloadSpinner.visibility = View.GONE
                binding.downloadLabel.text = getString(R.string.btn_download)
                binding.downloadProgressBox.visibility = View.GONE
                binding.statusRow.visibility = View.GONE
            }

            is JobState.Running -> {
                binding.downloadBtn.isEnabled = false
                binding.downloadBtn.alpha = 0.86f
                binding.downloadBtn.setBackgroundResource(R.drawable.bg_primary_btn)
                binding.downloadSpinner.visibility = View.VISIBLE
                binding.downloadLabel.text = st.statusText

                binding.downloadProgressBox.visibility = View.VISIBLE
                val pct = st.progressPct.coerceIn(0, 100)
                binding.downloadProgressPct.text = if (st.progressPct < 0) "" else getString(R.string.percent, pct)
                binding.downloadProgressBar.isIndeterminate = st.progressPct < 0
                if (st.progressPct >= 0) binding.downloadProgressBar.setProgress(pct, true)

                binding.statusRow.visibility = View.VISIBLE
                binding.statusText.visibility = View.GONE
                binding.statusActionBtn.visibility = View.VISIBLE
                binding.statusActionBtn.text = getString(R.string.btn_cancel)
                binding.statusActionBtn.paintFlags = binding.statusActionBtn.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
                binding.statusActionBtn.setTextColor(ContextCompat.getColor(this, R.color.ink_secondary))
                binding.statusActionBtn.setOnClickListener {
                    val cancelIntent = Intent(this, DownloadForegroundService::class.java).apply {
                        action = DownloadForegroundService.ACTION_CANCEL
                    }
                    startService(cancelIntent)
                }
            }

            is JobState.Success -> {
                binding.downloadBtn.isEnabled = true
                binding.downloadBtn.alpha = 1f
                binding.downloadBtn.setBackgroundResource(R.drawable.bg_success_btn)
                binding.downloadSpinner.visibility = View.GONE
                binding.downloadLabel.text = getString(R.string.btn_downloaded)
                binding.downloadProgressBox.visibility = View.GONE

                binding.statusRow.visibility = View.VISIBLE
                binding.statusText.visibility = View.VISIBLE
                binding.statusText.setTextColor(ContextCompat.getColor(this, R.color.ink_secondary))
                binding.statusText.text = 
                    getString(R.string.saved_to_library, TimeUtils.formatSize(st.sizeBytes, labels.locale))

                binding.statusActionBtn.visibility = View.VISIBLE
                revealStatus()
                binding.statusActionBtn.text = getString(R.string.library_listen_btn)
                binding.statusActionBtn.setTextColor(ContextCompat.getColor(this, R.color.rose_primary))
                binding.statusActionBtn.paintFlags = binding.statusActionBtn.paintFlags or Paint.UNDERLINE_TEXT_FLAG
                binding.statusActionBtn.setOnClickListener {
                    setMainTab(TAB_LIBRARY)
                    val target = st.libraryItem
                        ?: libraryItems.firstOrNull { it.uriString == st.uri.toString() }
                    if (target != null) {
                        playLibraryItem(target, openFullPlayer = true)
                    }
                }
            }

            is JobState.Error -> {
                binding.downloadBtn.isEnabled = true
                binding.downloadBtn.alpha = 1f
                binding.downloadBtn.setBackgroundResource(R.drawable.bg_primary_btn)
                binding.downloadSpinner.visibility = View.GONE
                binding.downloadLabel.text = getString(R.string.btn_download)
                binding.downloadProgressBox.visibility = View.GONE
                showError(st.message)
            }
        }
    }

    /** The status line sits below the button, often under the edge of the screen. */
    private fun revealStatus() {
        binding.createPage.post { binding.createPage.smoothScrollTo(0, binding.createCard.bottom) }
    }

    private fun showError(msg: String) {
        binding.statusRow.visibility = View.VISIBLE
        binding.statusText.visibility = View.VISIBLE
        binding.statusText.setTextColor(ContextCompat.getColor(this, R.color.danger))
        binding.statusText.text = msg
        binding.statusActionBtn.visibility = View.GONE
        revealStatus()
    }

    private fun simpleWatcher(onAfter: () -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onAfter()
    }

    private fun showSmooth(view: View) {
        if (view.visibility == View.VISIBLE && view.alpha >= 0.99f) return
        view.animate().cancel()
        val shift = -6f * resources.displayMetrics.density
        view.alpha = 0f
        view.translationY = shift
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(140L)
            .setInterpolator(easeOut)
            .start()
    }

    private fun hideSmooth(view: View) {
        if (view.visibility == View.GONE) return
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .setDuration(100L)
            .setInterpolator(easeOut)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
            }
            .start()
    }

    private inner class VideoItemController(val itemBinding: ItemVideoSourceBinding) {
        var itemMode: String = "full"
            private set
        var durationSec: Long? = null
        private var lastUrl: String? = null
        private var itemFetchJob: Job? = null
        private var suppress = false

        /** The user set the range, so a late answer from YouTube must not reset it. */
        private var rangeEdited = false

        init {
            itemBinding.itemModeSegment.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
                val innerW = (container.width - container.paddingLeft - container.paddingRight) / 2
                if (innerW > 0 && itemBinding.itemModeIndicator.layoutParams.width != innerW) {
                    itemBinding.itemModeIndicator.layoutParams =
                        itemBinding.itemModeIndicator.layoutParams.apply { width = innerW }
                    itemBinding.itemModeIndicator.translationX =
                        if (itemMode == "range") innerW.toFloat() else 0f
                }
            }

            attachDragReorder(this)
            itemBinding.itemModeFullBtn.isSelected = true
            listOf(
                itemBinding.itemRemoveBtn, itemBinding.itemPasteBtn,
                itemBinding.itemModeFullBtn, itemBinding.itemModeRangeBtn
            ).forEach { announceAsButton(it) }

            itemBinding.itemRemoveBtn.setOnClickListener { removeVideoCard(this) }

            itemBinding.itemPasteBtn.setOnClickListener {
                val clip = readClipboardUrl() ?: return@setOnClickListener
                setUrl(clip)
                clearDownloadTerminalState()
            }

            itemBinding.itemUrlInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    clearDownloadTerminalState()
                    val extracted = TimeUtils.extractYoutubeUrl(s?.toString().orEmpty())
                    if (extracted != null) {
                        scheduleItemFetch(extracted)
                    } else {
                        itemFetchJob?.cancel()
                        lastUrl = null
                        durationSec = null
                        rangeEdited = false
                        hideSmooth(itemBinding.itemMetaRow)
                        itemBinding.itemRangeSlider.visibility = View.GONE
                        updateTotalDuration()
                    }
                }
            })

            itemBinding.itemModeFullBtn.setOnClickListener { switchItemMode("full") }
            itemBinding.itemModeRangeBtn.setOnClickListener { switchItemMode("range") }

            // Must be registered first so the listeners below always see the formatted time
            attachClockMask(itemBinding.itemStartInput)
            attachClockMask(itemBinding.itemEndInput)

            itemBinding.itemStartInput.addTextChangedListener(simpleWatcher {
                if (suppress) return@simpleWatcher
                rangeEdited = true
                clearDownloadTerminalState()
                val s = TimeUtils.parseClockLenient(itemBinding.itemStartInput.text?.toString())
                val dur = durationSec
                if (s != null && dur != null && dur > 1L) {
                    val maxStart = (dur - 1L).coerceAtLeast(0L)
                    val clampedStart = s.coerceIn(0L, maxStart)
                    if (s > maxStart) {
                        suppress = true
                        val f = TimeUtils.formatClock(clampedStart)
                        itemBinding.itemStartInput.setText(f)
                        itemBinding.itemStartInput.setSelection(f.length)
                        suppress = false
                    }
                    val curEnd = itemBinding.itemRangeSlider.getEndSec().coerceIn(clampedStart + 1L, dur)
                    suppress = true
                    itemBinding.itemRangeSlider.setRange(clampedStart, curEnd)
                    val parsedEnd = TimeUtils.parseClockLenient(itemBinding.itemEndInput.text?.toString())
                    if (parsedEnd != null && parsedEnd <= clampedStart) {
                        itemBinding.itemEndInput.setText(TimeUtils.formatClock(curEnd))
                    }
                    suppress = false
                }
                updateTotalDuration()
            })

            itemBinding.itemEndInput.addTextChangedListener(simpleWatcher {
                if (suppress) return@simpleWatcher
                rangeEdited = true
                clearDownloadTerminalState()
                val e = TimeUtils.parseClockLenient(itemBinding.itemEndInput.text?.toString())
                val dur = durationSec
                if (e != null && dur != null && dur > 1L) {
                    val clampedEnd = e.coerceIn(1L, dur)
                    if (e > dur) {
                        suppress = true
                        val f = TimeUtils.formatClock(clampedEnd)
                        itemBinding.itemEndInput.setText(f)
                        itemBinding.itemEndInput.setSelection(f.length)
                        suppress = false
                    }
                    val curStart = itemBinding.itemRangeSlider.getStartSec().coerceAtMost((clampedEnd - 1L).coerceAtLeast(0L))
                    suppress = true
                    itemBinding.itemRangeSlider.setRange(curStart, clampedEnd)
                    suppress = false
                }
                updateTotalDuration()
            })

            val blurNorm = View.OnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) normalizeRange()
            }
            itemBinding.itemStartInput.onFocusChangeListener = blurNorm
            itemBinding.itemEndInput.onFocusChangeListener = blurNorm

            itemBinding.itemRangeSlider.onRangeChanged = { s, e, fromUser ->
                if (fromUser && !suppress) {
                    rangeEdited = true
                    clearDownloadTerminalState()
                    suppress = true
                    itemBinding.itemStartInput.setText(TimeUtils.formatClock(s))
                    itemBinding.itemEndInput.setText(TimeUtils.formatClock(e))
                    suppress = false
                    updateTotalDuration()
                }
            }
        }

        private fun attachClockMask(input: EditText) {
            input.addTextChangedListener(object : TextWatcher {
                private var colonDeletedAt = -1

                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    colonDeletedAt = if (!suppress && count == 1 && after == 0 && s?.get(start) == ':') start else -1
                }

                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

                override fun afterTextChanged(s: Editable?) {
                    if (suppress || s == null) return
                    var raw = s.toString()
                    var caret = input.selectionEnd.coerceIn(0, raw.length)
                    // Backspace on the colon removes the digit before it, so the key never seems dead
                    if (colonDeletedAt > 0) {
                        raw = raw.removeRange(colonDeletedAt - 1, colonDeletedAt)
                        caret = colonDeletedAt - 1
                    }
                    colonDeletedAt = -1
                    val (masked, pos) = TimeUtils.maskClock(raw, caret)
                    if (masked != s.toString()) {
                        suppress = true
                        s.replace(0, s.length, masked)
                        suppress = false
                    }
                    input.setSelection(pos.coerceIn(0, input.text.length))
                }
            })
        }

        fun saveState(): Array<String> = arrayOf(
            getRawUrl(),
            itemMode,
            itemBinding.itemStartInput.text.toString(),
            itemBinding.itemEndInput.text.toString()
        )

        fun restoreState(state: Array<String>) {
            val (url, mode, start, end) = state
            suppress = true
            itemBinding.itemStartInput.setText(start)
            itemBinding.itemEndInput.setText(end)
            suppress = false
            if (url.isNotEmpty()) setUrl(url)
            rangeEdited = end.isNotEmpty() || (start.isNotEmpty() && start != "00:00")
            switchItemMode(mode)
        }

        fun getRawUrl(): String = itemBinding.itemUrlInput.text?.toString()?.trim().orEmpty()

        fun setUrl(url: String) {
            itemBinding.itemUrlInput.setText(url)
            itemBinding.itemUrlInput.setSelection(url.length)
            TimeUtils.extractYoutubeUrl(url)?.let { scheduleItemFetch(it) }
        }

        fun clearContent() {
            itemFetchJob?.cancel()
            lastUrl = null
            durationSec = null
            suppress = true
            itemBinding.itemUrlInput.setText("")
            itemBinding.itemStartInput.setText("00:00")
            itemBinding.itemEndInput.setText("")
            itemBinding.itemRangeSlider.visibility = View.GONE
            suppress = false
            hideSmooth(itemBinding.itemMetaRow)
            if (itemMode != "full") {
                switchItemMode("full")
            }
            clearDownloadTerminalState()
            updateTotalDuration()
        }

        fun getClipSeconds(): Long? {
            if (TimeUtils.extractYoutubeUrl(getRawUrl()) == null) return null
            if (itemMode == "full") return durationSec?.takeIf { it > 0L }
            val s = TimeUtils.parseClockLenient(itemBinding.itemStartInput.text?.toString()) ?: return null
            val e = TimeUtils.parseClockLenient(itemBinding.itemEndInput.text?.toString()) ?: return null
            return if (e > s) e - s else null
        }

        fun normalizeRange() {
            val dur = durationSec ?: return
            if (dur <= 1L) return
            val s = TimeUtils.parseClockLenient(itemBinding.itemStartInput.text?.toString())
            val e = TimeUtils.parseClockLenient(itemBinding.itemEndInput.text?.toString())
            val (cs, ce) = TimeUtils.clampRange(s, e, dur)
            suppress = true
            itemBinding.itemStartInput.setText(TimeUtils.formatClock(cs))
            itemBinding.itemEndInput.setText(TimeUtils.formatClock(ce))
            itemBinding.itemRangeSlider.setRange(cs, ce)
            suppress = false
            updateTotalDuration()
        }

        private fun switchItemMode(newMode: String) {
            if (itemMode == newMode) return
            clearDownloadTerminalState()
            itemMode = newMode
            val isRange = newMode == "range"
            animateSegmentPill(
                indicator = itemBinding.itemModeIndicator,
                first = itemBinding.itemModeFullBtn,
                second = itemBinding.itemModeRangeBtn,
                secondSelected = isRange
            )
            if (isRange) {
                if (durationSec != null && itemBinding.itemRangeSlider.visibility != View.VISIBLE) {
                    syncItemSlider(durationSec!!)
                }
                showSmooth(itemBinding.itemRangePanel)
            } else {
                hideSmooth(itemBinding.itemRangePanel)
            }
            updateTotalDuration()
        }

        private fun syncItemSlider(dur: Long) {
            if (dur <= 1L) {
                itemBinding.itemRangeSlider.visibility = View.GONE
                return
            }
            val typed = if (!rangeEdited) null else {
                TimeUtils.parseClockLenient(itemBinding.itemStartInput.text?.toString()) to
                    TimeUtils.parseClockLenient(itemBinding.itemEndInput.text?.toString())
            }
            val (start, end) = TimeUtils.clampRange(typed?.first, typed?.second, dur)
            suppress = true
            itemBinding.itemRangeSlider.setDuration(dur)
            itemBinding.itemRangeSlider.setRange(start, end)
            itemBinding.itemStartInput.setText(TimeUtils.formatClock(start))
            itemBinding.itemEndInput.setText(TimeUtils.formatClock(end))
            itemBinding.itemRangeSlider.visibility = View.VISIBLE
            suppress = false
        }

        private fun scheduleItemFetch(url: String) {
            if (url == lastUrl) return
            itemFetchJob?.cancel()
            if (lastUrl != null) rangeEdited = false // a different video
            lastUrl = url
            durationSec = null

            itemBinding.itemTitleText.setText(R.string.info_loading)
            itemBinding.itemDurationText.text = "…"
            showSmooth(itemBinding.itemMetaRow)

            itemFetchJob = lifecycleScope.launch {
                delay(320L)
                try {
                    // Interruptible: a changed or removed link stops its yt-dlp instead of slowing the next one
                    val meta = runInterruptible(Dispatchers.IO) {
                        MediaEngine.fetchInfo(applicationContext, url)
                    }
                    if (lastUrl != url) return@launch
                    durationSec = meta.durationSec
                    itemBinding.itemTitleText.text = meta.title.ifEmpty { getString(R.string.youtube_video) }
                    itemBinding.itemDurationText.text = meta.durationSec?.let { TimeUtils.formatClock(it) } ?: "—"
                    showSmooth(itemBinding.itemMetaRow)
                    meta.durationSec?.let { syncItemSlider(it) }
                    updateTotalDuration()
                } catch (e: Throwable) {
                    if (lastUrl != url || e is CancellationException) return@launch
                    itemBinding.itemTitleText.setText(R.string.info_failed)
                    itemBinding.itemDurationText.setText(R.string.dash)
                }
            }
        }

        fun dispose() {
            itemFetchJob?.cancel()
            itemBinding.itemModeIndicator.animate().cancel()
            itemBinding.itemRangePanel.animate().cancel()
            itemBinding.itemMetaRow.animate().cancel()
        }
    }

    companion object {
        private const val TAB_LIBRARY = 0
        private const val TAB_CREATE = 1
        private const val MAX_VIDEOS = 10
        private const val MAX_CONTENT_DP = 640
        private const val RELEASES_URL = "https://github.com/Akifulutas/youtube-tekrar/releases"

        private const val STATE_TAB = "tab"
        private const val STATE_FORMAT = "format"
        private const val STATE_REPEATS = "repeats"
        private const val STATE_PLAYER = "player"
        private const val STATE_CARD = "card_"
    }
}
