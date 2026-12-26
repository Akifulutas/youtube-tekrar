package com.yasemin.kurantekrar

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.yasemin.kurantekrar.databinding.ActivityMainBinding
import com.yasemin.kurantekrar.databinding.ItemVideoSourceBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var binding: ActivityMainBinding

    private var appMode: String = "single" // "single" | "multi"
    private var mode: String = "full"      // single mode: "full" | "range"
    private var format: String = "mp3"     // "mp3" | "mp4"

    private var videoTitle: String? = null
    private var videoDurationSec: Long? = null
    private var lastFetchedUrl: String? = null
    private var fetchJob: Job? = null
    private var suppressRangeCallbacks = false

    private val multiItems = mutableListOf<MultiItemController>()
    private val easeOut = DecelerateInterpolator(1.6f)

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startDownloadPipeline()
        } else {
            showError("Dosyayı kaydetmek için depolama izni gerekiyor.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeInsets()
        setupSegmentIndicators()
        setupListeners()
        observeServiceState()

        handleIncomingIntent(intent)
        updateTotalDuration()

        // Defer non-critical background prep until AFTER the first frame finishes drawing
        Looper.myQueue().addIdleHandler {
            lifecycleScope.launch(Dispatchers.IO) {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                try {
                    MediaEngine.cleanupStaleWorkDirs(applicationContext)
                    MediaEngine.warmUpBinariesOnly(applicationContext)
                } catch (_: Throwable) {
                }
            }
            false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        fetchJob?.cancel()
        multiItems.forEach { it.dispose() }
        binding.appModeIndicator.animate().cancel()
        binding.modeIndicator.animate().cancel()
        binding.formatIndicator.animate().cancel()
        binding.rangePanel.animate().cancel()
        binding.metaRow.animate().cancel()
        binding.downloadBtn.animate().cancel()
        super.onDestroy()
    }

    private fun applyEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScroll) { view, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }
    }

    private fun setupSegmentIndicators() {
        binding.appModeSegment.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
            val innerW = (container.width - container.paddingLeft - container.paddingRight) / 2
            if (innerW > 0 && binding.appModeIndicator.layoutParams.width != innerW) {
                binding.appModeIndicator.layoutParams = binding.appModeIndicator.layoutParams.apply { width = innerW }
                binding.appModeIndicator.translationX = if (appMode == "multi") innerW.toFloat() else 0f
            }
        }
        binding.modeSegment.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
            val innerW = (container.width - container.paddingLeft - container.paddingRight) / 2
            if (innerW > 0 && binding.modeIndicator.layoutParams.width != innerW) {
                binding.modeIndicator.layoutParams = binding.modeIndicator.layoutParams.apply { width = innerW }
                binding.modeIndicator.translationX = if (mode == "range") innerW.toFloat() else 0f
            }
        }
        binding.formatSegment.addOnLayoutChangeListener { container, _, _, _, _, _, _, _, _ ->
            val innerW = (container.width - container.paddingLeft - container.paddingRight) / 2
            if (innerW > 0 && binding.formatIndicator.layoutParams.width != innerW) {
                binding.formatIndicator.layoutParams = binding.formatIndicator.layoutParams.apply { width = innerW }
                binding.formatIndicator.translationX = if (format == "mp4") innerW.toFloat() else 0f
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            val url = TimeUtils.extractYoutubeUrl(shared) ?: shared?.trim()
            if (!url.isNullOrBlank()) {
                if (appMode == "multi") {
                    val emptyTarget = multiItems.firstOrNull { it.getRawUrl().isBlank() }
                        ?: if (multiItems.size < MAX_MULTI_VIDEOS) addMultiVideoCard() else multiItems.last()
                    emptyTarget.setUrl(url)
                } else {
                    binding.urlInput.setText(url)
                    binding.urlInput.setSelection(url.length)
                    scheduleMetadataFetch(url)
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        binding.tabSingleBtn.setOnClickListener { setAppMode("single") }
        binding.tabMultiBtn.setOnClickListener { setAppMode("multi") }

        binding.addVideoBtn.setOnClickListener {
            if (multiItems.size >= MAX_MULTI_VIDEOS) {
                Toast.makeText(this, "En fazla $MAX_MULTI_VIDEOS video eklenebilir", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            DownloadForegroundService.clearTerminalState()
            addMultiVideoCard(animate = true)
            updateTotalDuration()
        }

        binding.pasteBtn.setOnClickListener {
            val clip = readClipboardUrl() ?: return@setOnClickListener
            binding.urlInput.setText(clip)
            binding.urlInput.setSelection(clip.length)
            DownloadForegroundService.clearTerminalState()
            scheduleMetadataFetch(clip)
        }

        binding.urlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                DownloadForegroundService.clearTerminalState()
                val extracted = TimeUtils.extractYoutubeUrl(s?.toString().orEmpty())
                if (extracted != null) {
                    scheduleMetadataFetch(extracted)
                } else {
                    fetchJob?.cancel()
                    lastFetchedUrl = null
                    videoTitle = null
                    videoDurationSec = null
                    hideSmooth(binding.metaRow)
                    binding.rangeSlider.visibility = View.GONE
                    updateTotalDuration()
                }
            }
        })

        binding.modeFullBtn.setOnClickListener { setMode("full") }
        binding.modeRangeBtn.setOnClickListener { setMode("range") }

        binding.formatMp3Btn.setOnClickListener { setFormat("mp3") }
        binding.formatMp4Btn.setOnClickListener { setFormat("mp4") }

        binding.startInput.addTextChangedListener(simpleWatcher {
            if (suppressRangeCallbacks) return@simpleWatcher
            DownloadForegroundService.clearTerminalState()
            val start = TimeUtils.parseClock(binding.startInput.text?.toString())
            val dur = videoDurationSec
            if (start != null && dur != null && dur > 1L) {
                val maxStart = (dur - 1L).coerceAtLeast(0L)
                val clampedStart = start.coerceIn(0L, maxStart)
                if (start > maxStart) {
                    suppressRangeCallbacks = true
                    val formatted = TimeUtils.formatClock(clampedStart)
                    binding.startInput.setText(formatted)
                    binding.startInput.setSelection(formatted.length)
                    suppressRangeCallbacks = false
                }
                val currentEnd = binding.rangeSlider.getEndSec().coerceIn(clampedStart + 1L, dur)
                suppressRangeCallbacks = true
                binding.rangeSlider.setRange(clampedStart, currentEnd)
                val parsedEnd = TimeUtils.parseClock(binding.endInput.text?.toString())
                if (parsedEnd != null && parsedEnd <= clampedStart) {
                    binding.endInput.setText(TimeUtils.formatClock(currentEnd))
                }
                suppressRangeCallbacks = false
            }
            updateTotalDuration()
        })

        binding.endInput.addTextChangedListener(simpleWatcher {
            if (suppressRangeCallbacks) return@simpleWatcher
            DownloadForegroundService.clearTerminalState()
            val end = TimeUtils.parseClock(binding.endInput.text?.toString())
            val dur = videoDurationSec
            if (end != null && dur != null && dur > 1L) {
                val clampedEnd = end.coerceIn(1L, dur)
                if (end > dur) {
                    suppressRangeCallbacks = true
                    val formatted = TimeUtils.formatClock(clampedEnd)
                    binding.endInput.setText(formatted)
                    binding.endInput.setSelection(formatted.length)
                    suppressRangeCallbacks = false
                }
                val currentStart = binding.rangeSlider.getStartSec().coerceAtMost((clampedEnd - 1L).coerceAtLeast(0L))
                suppressRangeCallbacks = true
                binding.rangeSlider.setRange(currentStart, clampedEnd)
                suppressRangeCallbacks = false
            }
            updateTotalDuration()
        })

        val normalizeRangeOnBlur = View.OnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) normalizeRangeInputs()
        }
        binding.startInput.onFocusChangeListener = normalizeRangeOnBlur
        binding.endInput.onFocusChangeListener = normalizeRangeOnBlur

        binding.rangeSlider.onRangeChanged = { s, e, fromUser ->
            if (fromUser && !suppressRangeCallbacks) {
                DownloadForegroundService.clearTerminalState()
                suppressRangeCallbacks = true
                binding.startInput.setText(TimeUtils.formatClock(s))
                binding.endInput.setText(TimeUtils.formatClock(e))
                suppressRangeCallbacks = false
                updateTotalDuration()
            }
        }

        binding.repeatInput.addTextChangedListener(simpleWatcher {
            if (suppressRangeCallbacks) return@simpleWatcher
            DownloadForegroundService.clearTerminalState()
            val raw = binding.repeatInput.text?.toString()?.trim().orEmpty()
            val num = raw.toIntOrNull()
            if (num != null && num > 500) {
                suppressRangeCallbacks = true
                binding.repeatInput.setText("500")
                binding.repeatInput.setSelection(3)
                suppressRangeCallbacks = false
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
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.982f).scaleY(0.982f).setDuration(75L).setInterpolator(easeOut).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(110L).setInterpolator(easeOut).start()
                }
            }
            false
        }

        binding.downloadBtn.setOnClickListener {
            if (DownloadForegroundService.state.value is JobState.Running) return@setOnClickListener
            if (appMode == "single") {
                normalizeRangeInputs()
            } else {
                multiItems.forEach { it.normalizeRange() }
            }
            validateAndLaunchDownload()
        }
    }

    private fun setAppMode(newAppMode: String) {
        if (appMode == newAppMode) return
        DownloadForegroundService.clearTerminalState()
        appMode = newAppMode
        val isMulti = newAppMode == "multi"
        animateSegmentPill(
            indicator = binding.appModeIndicator,
            first = binding.tabSingleBtn,
            second = binding.tabMultiBtn,
            secondSelected = isMulti
        )

        if (isMulti) {
            if (multiItems.isEmpty()) {
                val first = addMultiVideoCard(animate = false)
                addMultiVideoCard(animate = false)
                val existingSingleUrl = binding.urlInput.text?.toString()?.trim().orEmpty()
                if (existingSingleUrl.isNotEmpty()) {
                    first.setUrl(existingSingleUrl)
                }
            }
            binding.singleVideoSection.visibility = View.GONE
            showSmooth(binding.multiVideoSection)
            binding.repeatLabel.text = getString(R.string.label_repeats_multi)
            binding.formatLabel.text = getString(R.string.label_format_multi)
        } else {
            binding.multiVideoSection.visibility = View.GONE
            showSmooth(binding.singleVideoSection)
            binding.repeatLabel.text = getString(R.string.label_repeats)
            binding.formatLabel.text = getString(R.string.label_format)
        }
        updateTotalDuration()
    }

    private fun addMultiVideoCard(animate: Boolean = false): MultiItemController {
        val itemBinding = ItemVideoSourceBinding.inflate(
            LayoutInflater.from(this),
            binding.multiVideoContainer,
            false
        )
        val controller = MultiItemController(itemBinding)
        multiItems.add(controller)
        binding.multiVideoContainer.addView(itemBinding.root)
        refreshMultiItemLabels()
        if (animate) showSmooth(itemBinding.root)
        return controller
    }

    private fun removeMultiVideoCard(controller: MultiItemController) {
        if (multiItems.size <= 2) return
        DownloadForegroundService.clearTerminalState()
        controller.dispose()
        multiItems.remove(controller)
        binding.multiVideoContainer.removeView(controller.itemBinding.root)
        refreshMultiItemLabels()
        updateTotalDuration()
    }

    private fun refreshMultiItemLabels() {
        val showRemove = multiItems.size > 2
        multiItems.forEachIndexed { idx, ctrl ->
            ctrl.itemBinding.itemLabel.text = "Video ${idx + 1}"
            ctrl.itemBinding.itemRemoveBtn.visibility = if (showRemove) View.VISIBLE else View.GONE
        }
        binding.addVideoBtn.visibility = if (multiItems.size < MAX_MULTI_VIDEOS) View.VISIBLE else View.GONE
    }

    private fun readClipboardUrl(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (clipText.isNullOrBlank()) {
            Toast.makeText(this, "Panoda link yok", Toast.LENGTH_SHORT).show()
            return null
        }
        return TimeUtils.extractYoutubeUrl(clipText) ?: clipText
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupRepeatStepper(button: View, delta: Int) {
        var holdJob: Job? = null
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
        if (next != current) {
            setRepeatValue(next)
        }
    }

    private fun setRepeatValue(value: Int) {
        val clamped = value.coerceIn(1, 500)
        suppressRangeCallbacks = true
        val str = clamped.toString()
        binding.repeatInput.setText(str)
        binding.repeatInput.setSelection(str.length)
        suppressRangeCallbacks = false
        DownloadForegroundService.clearTerminalState()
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

    private fun normalizeRangeInputs() {
        val dur = videoDurationSec ?: return
        if (dur <= 1L) return
        val s = TimeUtils.parseClock(binding.startInput.text?.toString())
        val e = TimeUtils.parseClock(binding.endInput.text?.toString())
        val (clampedS, clampedE) = TimeUtils.clampRange(s, e, dur)
        suppressRangeCallbacks = true
        binding.startInput.setText(TimeUtils.formatClock(clampedS))
        binding.endInput.setText(TimeUtils.formatClock(clampedE))
        binding.rangeSlider.setRange(clampedS, clampedE)
        suppressRangeCallbacks = false
        updateTotalDuration()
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

    private fun scheduleMetadataFetch(url: String) {
        if (url == lastFetchedUrl) return
        fetchJob?.cancel()
        lastFetchedUrl = url

        binding.videoTitleText.text = "Video bilgisi alınıyor…"
        binding.videoDurationText.text = "…"
        showSmooth(binding.metaRow)

        fetchJob = lifecycleScope.launch {
            delay(320L)
            try {
                val meta = withContext(Dispatchers.IO) {
                    MediaEngine.fetchInfo(applicationContext, url)
                }
                if (lastFetchedUrl != url) return@launch
                videoTitle = meta.title.ifEmpty { null }
                videoDurationSec = meta.durationSec

                binding.videoTitleText.text = meta.title.ifEmpty { "YouTube videosu" }
                binding.videoDurationText.text = meta.durationSec?.let { TimeUtils.formatClock(it) } ?: "—"
                showSmooth(binding.metaRow)

                meta.durationSec?.let { syncSliderToDuration(it) }
                updateTotalDuration()
            } catch (_: Throwable) {
                if (lastFetchedUrl != url) return@launch
                hideSmooth(binding.metaRow)
            }
        }
    }

    private fun syncSliderToDuration(durationSec: Long) {
        if (durationSec <= 1L) {
            binding.rangeSlider.visibility = View.GONE
            return
        }
        suppressRangeCallbacks = true
        binding.rangeSlider.setDuration(durationSec)
        binding.startInput.setText(TimeUtils.formatClock(0L))
        binding.endInput.setText(TimeUtils.formatClock(durationSec))
        binding.rangeSlider.visibility = View.VISIBLE
        suppressRangeCallbacks = false
    }

    private fun setMode(newMode: String) {
        if (mode == newMode) return
        DownloadForegroundService.clearTerminalState()
        mode = newMode
        val isRange = newMode == "range"
        animateSegmentPill(
            indicator = binding.modeIndicator,
            first = binding.modeFullBtn,
            second = binding.modeRangeBtn,
            secondSelected = isRange
        )
        if (isRange) {
            if (videoDurationSec != null && binding.rangeSlider.visibility != View.VISIBLE) {
                syncSliderToDuration(videoDurationSec!!)
            }
            showSmooth(binding.rangePanel)
        } else {
            hideSmooth(binding.rangePanel)
        }
        updateTotalDuration()
    }

    private fun setFormat(newFormat: String) {
        if (format == newFormat) return
        DownloadForegroundService.clearTerminalState()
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
        val targetX = if (secondSelected) indicator.width.toFloat() else 0f
        indicator.animate().cancel()
        indicator.animate()
            .translationX(targetX)
            .setDuration(140L)
            .setInterpolator(easeOut)
            .start()

        val ink = ContextCompat.getColor(this, R.color.ink)
        val secondary = ContextCompat.getColor(this, R.color.ink_secondary)
        if (!secondSelected) {
            first.setTextColor(ink)
            first.setTypeface(null, Typeface.BOLD)
            second.setTextColor(secondary)
            second.setTypeface(null, Typeface.NORMAL)
        } else {
            second.setTextColor(ink)
            second.setTypeface(null, Typeface.BOLD)
            first.setTextColor(secondary)
            first.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun getSingleClipSeconds(): Long? {
        if (TimeUtils.extractYoutubeUrl(binding.urlInput.text?.toString().orEmpty()) == null) {
            return null
        }
        if (mode == "full") {
            return videoDurationSec?.takeIf { it > 0L }
        }
        val s = TimeUtils.parseClock(binding.startInput.text?.toString()) ?: return null
        val e = TimeUtils.parseClock(binding.endInput.text?.toString()) ?: return null
        return if (e > s) e - s else null
    }

    private fun getOnePassSeconds(): Long? {
        if (appMode == "single") {
            return getSingleClipSeconds()
        }
        var sum = 0L
        var anyValid = false
        for (item in multiItems) {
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
            TimeUtils.formatTotalDuration(onePass * repeats)
        } else {
            null
        }
        if (formatted == null) {
            binding.totalDurationText.text = getString(R.string.dash)
            binding.totalDurationText.setTextColor(ContextCompat.getColor(this, R.color.ink_muted))
        } else {
            binding.totalDurationText.text = formatted
            binding.totalDurationText.setTextColor(ContextCompat.getColor(this, R.color.ink))
        }
    }

    private fun collectValidatedSources(): List<VideoSourceSpec>? {
        if (appMode == "single") {
            val url = TimeUtils.extractYoutubeUrl(binding.urlInput.text?.toString().orEmpty())
            if (url == null) {
                showError("Lütfen geçerli bir YouTube video linki yapıştır.")
                binding.urlInput.requestFocus()
                return null
            }
            val isRange = mode == "range"
            var startSec = 0L
            var endSec = 0L
            if (isRange) {
                val s = TimeUtils.parseClock(binding.startInput.text?.toString())
                val e = TimeUtils.parseClock(binding.endInput.text?.toString())
                if (s == null || e == null) {
                    showError("Dakika aralığını 00:00 biçiminde gir.")
                    return null
                }
                if (e <= s) {
                    showError("Bitiş süresi başlangıç süresinden büyük olmalıdır.")
                    return null
                }
                val dur = videoDurationSec
                if (dur != null && e > dur) {
                    showError("Bitiş süresi video süresini (${TimeUtils.formatClock(dur)}) aşamaz.")
                    return null
                }
                startSec = s
                endSec = e
            }
            return listOf(
                VideoSourceSpec(
                    url = url,
                    isRange = isRange,
                    startSec = startSec,
                    endSec = endSec,
                    knownTitle = videoTitle,
                    knownDurationSec = videoDurationSec
                )
            )
        } else {
            val specs = mutableListOf<VideoSourceSpec>()
            for ((idx, item) in multiItems.withIndex()) {
                val label = "Video ${idx + 1}"
                val url = TimeUtils.extractYoutubeUrl(item.getRawUrl())
                if (url == null) {
                    showError("$label için geçerli bir YouTube linki yapıştır.")
                    item.itemBinding.itemUrlInput.requestFocus()
                    return null
                }
                val isRange = item.itemMode == "range"
                var startSec = 0L
                var endSec = 0L
                if (isRange) {
                    val s = TimeUtils.parseClock(item.itemBinding.itemStartInput.text?.toString())
                    val e = TimeUtils.parseClock(item.itemBinding.itemEndInput.text?.toString())
                    if (s == null || e == null) {
                        showError("$label dakika aralığını 00:00 biçiminde gir.")
                        return null
                    }
                    if (e <= s) {
                        showError("$label bitiş süresi başlangıçtan büyük olmalıdır.")
                        return null
                    }
                    val dur = item.durationSec
                    if (dur != null && e > dur) {
                        showError("$label bitiş süresi video süresini (${TimeUtils.formatClock(dur)}) aşamaz.")
                        return null
                    }
                    startSec = s
                    endSec = e
                }
                specs.add(
                    VideoSourceSpec(
                        url = url,
                        isRange = isRange,
                        startSec = startSec,
                        endSec = endSec,
                        knownTitle = item.title,
                        knownDurationSec = item.durationSec
                    )
                )
            }
            if (specs.size < 2) {
                showError("Birleştirme için en az 2 video ekle.")
                return null
            }
            return specs
        }
    }

    private fun validateAndLaunchDownload() {
        val repeats = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull()
        if (repeats == null || repeats !in 1..500) {
            showError("Tekrar sayısı 1 ile 500 arasında olmalıdır.")
            binding.repeatInput.requestFocus()
            return
        }

        if (collectValidatedSources() == null) return

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }

        startDownloadPipeline()
    }

    private fun startDownloadPipeline() {
        val sources = collectValidatedSources() ?: return
        val repeats = binding.repeatInput.text?.toString()?.trim()?.toIntOrNull() ?: 1

        val serviceIntent = Intent(this, DownloadForegroundService::class.java).apply {
            action = DownloadForegroundService.ACTION_START
            putExtra(DownloadForegroundService.EXTRA_URLS, sources.map { it.url }.toTypedArray())
            putExtra(DownloadForegroundService.EXTRA_IS_RANGES, sources.map { it.isRange }.toBooleanArray())
            putExtra(DownloadForegroundService.EXTRA_STARTS, sources.map { it.startSec }.toLongArray())
            putExtra(DownloadForegroundService.EXTRA_ENDS, sources.map { it.endSec }.toLongArray())
            putExtra(DownloadForegroundService.EXTRA_TITLES, sources.map { it.knownTitle ?: "" }.toTypedArray())
            putExtra(DownloadForegroundService.EXTRA_DURATIONS, sources.map { it.knownDurationSec ?: -1L }.toLongArray())
            putExtra(DownloadForegroundService.EXTRA_REPEATS, repeats)
            putExtra(DownloadForegroundService.EXTRA_FORMAT, format)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadForegroundService.state.collect { st ->
                    renderState(st)
                }
            }
        }
    }

    private fun renderState(st: JobState) {
        when (st) {
            is JobState.Idle -> {
                binding.downloadBtn.isEnabled = true
                binding.downloadBtn.alpha = 1f
                binding.downloadSpinner.visibility = View.GONE
                binding.downloadLabel.text = getString(R.string.btn_download)
                binding.statusRow.visibility = View.GONE
            }

            is JobState.Running -> {
                binding.downloadBtn.isEnabled = false
                binding.downloadBtn.alpha = 0.78f
                binding.downloadSpinner.visibility = View.VISIBLE
                binding.downloadLabel.text = st.statusText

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
                binding.downloadSpinner.visibility = View.GONE
                binding.downloadLabel.text = getString(R.string.btn_downloaded)

                binding.statusRow.visibility = View.VISIBLE
                binding.statusText.visibility = View.VISIBLE
                binding.statusText.setTextColor(ContextCompat.getColor(this, R.color.ink_secondary))
                binding.statusText.text = "İndirilenler'e kaydedildi (${TimeUtils.formatSize(st.sizeBytes)})"

                binding.statusActionBtn.visibility = View.VISIBLE
                binding.statusActionBtn.text = getString(R.string.btn_open)
                binding.statusActionBtn.setTextColor(ContextCompat.getColor(this, R.color.ink))
                binding.statusActionBtn.paintFlags = binding.statusActionBtn.paintFlags or Paint.UNDERLINE_TEXT_FLAG
                binding.statusActionBtn.setOnClickListener {
                    openDownloadedFile(st.uri, st.mimeType)
                }
            }

            is JobState.Error -> {
                binding.downloadBtn.isEnabled = true
                binding.downloadBtn.alpha = 1f
                binding.downloadSpinner.visibility = View.GONE
                binding.downloadLabel.text = getString(R.string.btn_download)
                showError(st.message)
            }
        }
    }

    private fun showError(msg: String) {
        binding.statusRow.visibility = View.VISIBLE
        binding.statusText.visibility = View.VISIBLE
        binding.statusText.setTextColor(ContextCompat.getColor(this, R.color.danger))
        binding.statusText.text = msg
        binding.statusActionBtn.visibility = View.GONE
    }

    private fun openDownloadedFile(uri: Uri, mimeType: String) {
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(viewIntent, "Dosyayı aç"))
        } catch (_: Throwable) {
            Toast.makeText(this, "Dosya İndirilenler / Kuran Tekrar klasöründe", Toast.LENGTH_LONG).show()
        }
    }

    private inner class MultiItemController(val itemBinding: ItemVideoSourceBinding) {
        var itemMode: String = "full"
            private set
        var title: String? = null
        var durationSec: Long? = null
        private var lastUrl: String? = null
        private var itemFetchJob: Job? = null
        private var suppress = false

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

            itemBinding.itemRemoveBtn.setOnClickListener {
                removeMultiVideoCard(this)
            }

            itemBinding.itemPasteBtn.setOnClickListener {
                val clip = readClipboardUrl() ?: return@setOnClickListener
                setUrl(clip)
                DownloadForegroundService.clearTerminalState()
            }

            itemBinding.itemUrlInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    DownloadForegroundService.clearTerminalState()
                    val extracted = TimeUtils.extractYoutubeUrl(s?.toString().orEmpty())
                    if (extracted != null) {
                        scheduleItemFetch(extracted)
                    } else {
                        itemFetchJob?.cancel()
                        lastUrl = null
                        title = null
                        durationSec = null
                        hideSmooth(itemBinding.itemMetaRow)
                        itemBinding.itemRangeSlider.visibility = View.GONE
                        updateTotalDuration()
                    }
                }
            })

            itemBinding.itemModeFullBtn.setOnClickListener { switchItemMode("full") }
            itemBinding.itemModeRangeBtn.setOnClickListener { switchItemMode("range") }

            itemBinding.itemStartInput.addTextChangedListener(simpleWatcher {
                if (suppress) return@simpleWatcher
                DownloadForegroundService.clearTerminalState()
                val s = TimeUtils.parseClock(itemBinding.itemStartInput.text?.toString())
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
                    val parsedEnd = TimeUtils.parseClock(itemBinding.itemEndInput.text?.toString())
                    if (parsedEnd != null && parsedEnd <= clampedStart) {
                        itemBinding.itemEndInput.setText(TimeUtils.formatClock(curEnd))
                    }
                    suppress = false
                }
                updateTotalDuration()
            })

            itemBinding.itemEndInput.addTextChangedListener(simpleWatcher {
                if (suppress) return@simpleWatcher
                DownloadForegroundService.clearTerminalState()
                val e = TimeUtils.parseClock(itemBinding.itemEndInput.text?.toString())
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
                    DownloadForegroundService.clearTerminalState()
                    suppress = true
                    itemBinding.itemStartInput.setText(TimeUtils.formatClock(s))
                    itemBinding.itemEndInput.setText(TimeUtils.formatClock(e))
                    suppress = false
                    updateTotalDuration()
                }
            }
        }

        fun getRawUrl(): String = itemBinding.itemUrlInput.text?.toString()?.trim().orEmpty()

        fun setUrl(url: String) {
            itemBinding.itemUrlInput.setText(url)
            itemBinding.itemUrlInput.setSelection(url.length)
            TimeUtils.extractYoutubeUrl(url)?.let { scheduleItemFetch(it) }
        }

        fun getClipSeconds(): Long? {
            if (TimeUtils.extractYoutubeUrl(getRawUrl()) == null) return null
            if (itemMode == "full") return durationSec?.takeIf { it > 0L }
            val s = TimeUtils.parseClock(itemBinding.itemStartInput.text?.toString()) ?: return null
            val e = TimeUtils.parseClock(itemBinding.itemEndInput.text?.toString()) ?: return null
            return if (e > s) e - s else null
        }

        fun normalizeRange() {
            val dur = durationSec ?: return
            if (dur <= 1L) return
            val s = TimeUtils.parseClock(itemBinding.itemStartInput.text?.toString())
            val e = TimeUtils.parseClock(itemBinding.itemEndInput.text?.toString())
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
            DownloadForegroundService.clearTerminalState()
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
            suppress = true
            itemBinding.itemRangeSlider.setDuration(dur)
            itemBinding.itemStartInput.setText(TimeUtils.formatClock(0L))
            itemBinding.itemEndInput.setText(TimeUtils.formatClock(dur))
            itemBinding.itemRangeSlider.visibility = View.VISIBLE
            suppress = false
        }

        private fun scheduleItemFetch(url: String) {
            if (url == lastUrl) return
            itemFetchJob?.cancel()
            lastUrl = url

            itemBinding.itemTitleText.text = "Video bilgisi alınıyor…"
            itemBinding.itemDurationText.text = "…"
            showSmooth(itemBinding.itemMetaRow)

            itemFetchJob = lifecycleScope.launch {
                delay(320L)
                try {
                    val meta = withContext(Dispatchers.IO) {
                        MediaEngine.fetchInfo(applicationContext, url)
                    }
                    if (lastUrl != url) return@launch
                    title = meta.title.ifEmpty { null }
                    durationSec = meta.durationSec
                    itemBinding.itemTitleText.text = meta.title.ifEmpty { "YouTube videosu" }
                    itemBinding.itemDurationText.text = meta.durationSec?.let { TimeUtils.formatClock(it) } ?: "—"
                    showSmooth(itemBinding.itemMetaRow)
                    meta.durationSec?.let { syncItemSlider(it) }
                    updateTotalDuration()
                } catch (_: Throwable) {
                    if (lastUrl != url) return@launch
                    hideSmooth(itemBinding.itemMetaRow)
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
        private const val MAX_MULTI_VIDEOS = 10
    }
}
