package com.khaled.rockstudio.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Outline
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.MediaController
import android.widget.SeekBar
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.khaled.rockstudio.R
import com.khaled.rockstudio.data.AppSettings
import com.khaled.rockstudio.data.DeviceScanResult
import com.khaled.rockstudio.data.DeviceScanner
import com.khaled.rockstudio.data.VideoGalleryRepo
import com.khaled.rockstudio.data.VideoItem
import com.khaled.rockstudio.databinding.ActivityMainBinding
import com.khaled.rockstudio.overlay.OverlayService
import com.khaled.rockstudio.record.RecordPhase
import com.khaled.rockstudio.record.RecordingStateBus
import com.khaled.rockstudio.record.ScreenRecordService
import com.khaled.rockstudio.security.PlayIntegrityHelper
import com.khaled.rockstudio.security.SecurityGuard
import com.khaled.rockstudio.updater.UpdateChecker
import com.khaled.rockstudio.updater.UpdateInfo
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var galleryAdapter: VideoGalleryAdapter

    private val ringAnimators = mutableListOf<ObjectAnimator>()
    private var pendingRecordAfterPerms = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (pendingRecordAfterPerms) {
            pendingRecordAfterPerms = false
            launchScreenCapturePrompt()
        } else {
            refreshGallery()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            ScreenRecordService.start(this, result.resultCode, result.data!!)
            if (AppSettings.isFloatingButtonEnabled(this) && canDrawOverlaysSafe()) {
                OverlayService.start(this)
            }
        } else {
            toast("تم إلغاء إذن تسجيل الشاشة")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 1. Runtime Integrity & Signature Verification (anti-tamper / anti-debug)
        val securityReport = SecurityGuard.verify(this)
        if (securityReport.isTampered) {
            AlertDialog.Builder(this)
                .setTitle("تحذير أمان — ROCK STUDIO")
                .setMessage(securityReport.statusSummaryAr + "\n\nيرجى تحميل النسخة الأصلية من المستودع الرسمي.")
                .setCancelable(false)
                .setPositiveButton("إغلاق") { _, _ -> finish() }
                .show()
            return
        }

        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        applyCircularClip(b.homeLionImg)
        applyCircularClip(b.aboutLionImg)
        setupLionAnimations()
        setupBottomNav()
        setupGallery()
        setupSettingsUI()
        setupActions()
        observeRecordingBus()

        // Display security + Play Integrity status cleanly
        b.aboutSecurityBadge.text = securityReport.statusSummaryAr
        lifecycleScope.launch {
            val integrity = PlayIntegrityHelper.checkEnvironment(this@MainActivity)
            b.aboutSecurityBadge.text = "${securityReport.statusSummaryAr}\n${integrity.messageAr}"
        }

        // Request basic media/notification permissions gracefully if needed
        requestStorageIfNeeded()

        // Start offline-safe background update check (reads version.json from GitHub)
        lifecycleScope.launch {
            val update = UpdateChecker.checkForUpdate()
            if (update != null) {
                showUpdateDialog(update)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::b.isInitialized) {
            b.particleView.setActive(true)
            ringAnimators.forEach { if (it.isPaused) it.resume() }
            syncSettingsUI()
        }
    }

    override fun onPause() {
        super.onPause()
        if (::b.isInitialized) {
            b.particleView.setActive(false)
            ringAnimators.forEach { it.pause() }
        }
    }

    override fun onDestroy() {
        ringAnimators.forEach { it.cancel() }
        ringAnimators.clear()
        super.onDestroy()
    }

    private fun applyCircularClip(view: View) {
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setOval(0, 0, v.width, v.height)
            }
        }
        view.clipToOutline = true
    }

    private fun setupLionAnimations() {
        listOf(b.homeLionRing, b.aboutLionRing).forEach { ring ->
            val rot = ObjectAnimator.ofFloat(ring, View.ROTATION, 0f, 360f).apply {
                duration = 14_000L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                start()
            }
            ringAnimators.add(rot)
        }
        listOf(b.homeLionImg, b.aboutLionImg).forEach { img ->
            val sx = PropertyValuesHolder.ofFloat(View.SCALE_X, 0.98f, 1.045f)
            val sy = PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.98f, 1.045f)
            val breath = ObjectAnimator.ofPropertyValuesHolder(img, sx, sy).apply {
                duration = 2600L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                start()
            }
            ringAnimators.add(breath)
        }
    }

    private fun setupBottomNav() {
        b.navHome.setOnClickListener { switchTab("home") }
        b.navGallery.setOnClickListener { switchTab("gallery") }
        b.navSettings.setOnClickListener { switchTab("settings") }
        b.navAbout.setOnClickListener { switchTab("about") }
    }

    private fun switchTab(tab: String) {
        b.pageHome.visibility = if (tab == "home") View.VISIBLE else View.GONE
        b.pageGallery.visibility = if (tab == "gallery") View.VISIBLE else View.GONE
        b.pageSettings.visibility = if (tab == "settings") View.VISIBLE else View.GONE
        b.pageAbout.visibility = if (tab == "about") View.VISIBLE else View.GONE

        val gold = ContextCompat.getColor(this, R.color.gold_bright)
        val muted = ContextCompat.getColor(this, R.color.text_muted)

        b.navIconHome.setColorFilter(if (tab == "home") gold else muted)
        b.navTxtHome.setTextColor(if (tab == "home") gold else muted)
        b.navIconGallery.setColorFilter(if (tab == "gallery") gold else muted)
        b.navTxtGallery.setTextColor(if (tab == "gallery") gold else muted)
        b.navIconSettings.setColorFilter(if (tab == "settings") gold else muted)
        b.navTxtSettings.setTextColor(if (tab == "settings") gold else muted)
        b.navIconAbout.setColorFilter(if (tab == "about") gold else muted)
        b.navTxtAbout.setTextColor(if (tab == "about") gold else muted)

        if (tab == "gallery") refreshGallery()
    }

    private fun setupActions() {
        b.btnActivate.setOnClickListener {
            val scan = DeviceScanner.scan(this)
            applyRecommendedProfile(scan)
            renderScanReport(scan)
            toast("تم فحص الجهاز وتفعيل أفضل إعدادات بدون لاج ✓")
        }

        b.btnRecordToggle.setOnClickListener {
            if (RecordingStateBus.isRecording) {
                ScreenRecordService.stop(this)
            } else {
                ensurePermsAndStartRecord()
            }
        }

        b.btnLaunchOverlay.setOnClickListener {
            if (!canDrawOverlaysSafe()) {
                requestOverlayPermission()
            } else {
                OverlayService.start(this)
                toast("تم تشغيل الزر العائم فوق الألعاب ✓")
            }
        }

        b.btnGalleryRefresh.setOnClickListener { refreshGallery() }

        b.btnCheckUpdate.setOnClickListener {
            b.btnCheckUpdate.isEnabled = false
            b.btnCheckUpdate.text = "جاري التحقق من التحديثات..."
            lifecycleScope.launch {
                val update = UpdateChecker.checkForUpdate()
                b.btnCheckUpdate.isEnabled = true
                b.btnCheckUpdate.text = "التحقق من التحديثات الآن"
                if (update != null) {
                    showUpdateDialog(update)
                } else {
                    toast("أنت تستخدم أحدث إصدار حالياً (V1.0.0 /2027) ✓")
                }
            }
        }
    }

    private fun applyRecommendedProfile(scan: DeviceScanResult) {
        AppSettings.setResolution(this, scan.recommendedRes)
        AppSettings.setFps(this, scan.recommendedFps)
        AppSettings.setQuality(this, scan.recommendedQuality)
        AppSettings.setAudioMode(this, scan.recommendedAudio)
        AppSettings.setActivated(this, true)
        AppSettings.setRecommendedTierLabel(this, scan.tierLabel)
        syncSettingsUI()
    }

    private fun renderScanReport(scan: DeviceScanResult) {
        b.scanResultCard.visibility = View.VISIBLE
        b.scanTierTitle.text = scan.tierLabel
        b.scanScoreBadge.text = "${scan.score}%"
        val internalTxt = if (scan.supportsInternalAudio) {
            "مدعوم (أندرويد ${scan.androidVersion})"
        } else {
            "بديل المايك الآمن (أندرويد ${scan.androidVersion} — صوت اللعبة الداخلي يتطلب 10+)"
        }
        val overlayTxt = if (scan.overlayGranted) "مفعّل ✓" else "يحتاج إذن الظهور فوق التطبيقات"
        val details = buildString {
            appendLine("• الجهاز: ${scan.deviceName}")
            appendLine("• النظام: Android ${scan.androidVersion} (API ${scan.apiLevel}) | ${scan.cpuAbi}")
            appendLine("• الذاكرة RAM: ${String.format("%.1f", scan.totalRamGb)} GB (متاح ${String.format("%.1f", scan.freeRamGb)} GB)")
            appendLine("• المساحة المتاحة: ${String.format("%.1f", scan.freeStorageGb)} GB")
            appendLine("• مشفّر الفيديو H.264: ${if (scan.hasHardwareH264) "مدعوم ✓" else "وضع التوافق"}")
            appendLine("• الصوت الداخلي: $internalTxt")
            appendLine("• الزر العائم: $overlayTxt")
            append("• الأمان: ${scan.securitySummary}")
        }
        b.scanDetailsText.text = details
    }

    private fun setupSettingsUI() {
        b.chipRes480.setOnClickListener { AppSettings.setResolution(this, AppSettings.RES_480P); syncSettingsUI() }
        b.chipRes720.setOnClickListener { AppSettings.setResolution(this, AppSettings.RES_720P); syncSettingsUI() }
        b.chipRes1080.setOnClickListener { AppSettings.setResolution(this, AppSettings.RES_1080P); syncSettingsUI() }

        b.chipFps24.setOnClickListener { AppSettings.setFps(this, 24); syncSettingsUI() }
        b.chipFps30.setOnClickListener { AppSettings.setFps(this, 30); syncSettingsUI() }
        b.chipFps60.setOnClickListener { AppSettings.setFps(this, 60); syncSettingsUI() }

        b.chipQLow.setOnClickListener { AppSettings.setQuality(this, AppSettings.QUALITY_LOW); syncSettingsUI() }
        b.chipQBalanced.setOnClickListener { AppSettings.setQuality(this, AppSettings.QUALITY_BALANCED); syncSettingsUI() }
        b.chipQHigh.setOnClickListener { AppSettings.setQuality(this, AppSettings.QUALITY_HIGH); syncSettingsUI() }

        b.chipAudBoth.setOnClickListener {
            if (!AppSettings.supportsInternalAudio) {
                toast("أندرويد 9 يستخدم المايك تلقائياً لمنع الكراش (الصوت الداخلي يتطلب أندرويد 10+)")
            }
            AppSettings.setAudioMode(this, AppSettings.AUDIO_BOTH)
            syncSettingsUI()
        }
        b.chipAudInternal.setOnClickListener {
            if (!AppSettings.supportsInternalAudio) {
                toast("الصوت الداخلي متاح على أندرويد 10+ — تم التبديل للمايك تلقائياً")
            }
            AppSettings.setAudioMode(this, AppSettings.AUDIO_INTERNAL)
            syncSettingsUI()
        }
        b.chipAudMic.setOnClickListener { AppSettings.setAudioMode(this, AppSettings.AUDIO_MIC); syncSettingsUI() }
        b.chipAudNone.setOnClickListener { AppSettings.setAudioMode(this, AppSettings.AUDIO_NONE); syncSettingsUI() }

        b.seekMicGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = 50 + progress
                b.txtMicGain.text = "$pct%"
                if (fromUser) AppSettings.setMicGainPercent(this@MainActivity, pct)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        b.switchNoiseGate.setOnCheckedChangeListener { _, checked ->
            AppSettings.setNoiseGateEnabled(this, checked)
        }
        b.switchFloating.setOnCheckedChangeListener { _, checked ->
            AppSettings.setFloatingButtonEnabled(this, checked)
            if (checked) {
                if (canDrawOverlaysSafe()) OverlayService.start(this)
                else requestOverlayPermission()
            } else {
                OverlayService.stop(this)
            }
        }
        b.switchCountdown.setOnCheckedChangeListener { _, checked ->
            AppSettings.setCountdownEnabled(this, checked)
        }

        syncSettingsUI()
    }

    private fun syncSettingsUI() {
        val res = AppSettings.getResolution(this)
        val fps = AppSettings.getFps(this)
        val q = AppSettings.getQuality(this)
        val aud = AppSettings.getAudioMode(this)
        val gain = AppSettings.getMicGainPercent(this)

        setChipState(b.chipRes480, res == AppSettings.RES_480P)
        setChipState(b.chipRes720, res == AppSettings.RES_720P)
        setChipState(b.chipRes1080, res == AppSettings.RES_1080P)

        setChipState(b.chipFps24, fps == 24)
        setChipState(b.chipFps30, fps == 30)
        setChipState(b.chipFps60, fps == 60)

        setChipState(b.chipQLow, q == AppSettings.QUALITY_LOW)
        setChipState(b.chipQBalanced, q == AppSettings.QUALITY_BALANCED)
        setChipState(b.chipQHigh, q == AppSettings.QUALITY_HIGH)

        setChipState(b.chipAudBoth, aud == AppSettings.AUDIO_BOTH)
        setChipState(b.chipAudInternal, aud == AppSettings.AUDIO_INTERNAL)
        setChipState(b.chipAudMic, aud == AppSettings.AUDIO_MIC)
        setChipState(b.chipAudNone, aud == AppSettings.AUDIO_NONE)

        b.audioCompatNote.text = if (AppSettings.supportsInternalAudio) {
            "✓ جهازك يدعم تسجيل صوت اللعبة الداخلي + المايك معاً"
        } else {
            "ℹ️ جهازك يعمل بأندرويد ${Build.VERSION.RELEASE} — يعمل بالمايك الآمن تلقائياً لمنع الكراش"
        }

        b.seekMicGain.progress = (gain - 50).coerceIn(0, 200)
        b.txtMicGain.text = "$gain%"
        b.switchNoiseGate.isChecked = AppSettings.isNoiseGateEnabled(this)
        b.switchFloating.isChecked = AppSettings.isFloatingButtonEnabled(this)
        b.switchCountdown.isChecked = AppSettings.isCountdownEnabled(this)

        val audLabel = when (aud) {
            AppSettings.AUDIO_BOTH -> "اللعبة + المايك"
            AppSettings.AUDIO_INTERNAL -> "صوت اللعبة"
            AppSettings.AUDIO_MIC -> "المايك"
            else -> "بدون صوت"
        }
        b.homeProfileSummary.text = "$res • $fps FPS • $audLabel"
        if (AppSettings.isActivated(this)) {
            b.btnActivate.text = "مفعّل ✓ — إعادة فحص الجهاز"
        }
    }

    private fun setChipState(view: View, active: Boolean) {
        view.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip)
    }

    private fun observeRecordingBus() {
        lifecycleScope.launch {
            RecordingStateBus.state.collect { st ->
                val h = st.elapsedSec / 3600
                val m = (st.elapsedSec % 3600) / 60
                val s = st.elapsedSec % 60
                b.homeTimerText.text = String.format("%02d:%02d:%02d", h, m, s)

                when (st.phase) {
                    RecordPhase.RECORDING -> {
                        b.homeRecDot.visibility = View.VISIBLE
                        b.homeStatusText.text = "جاري التسجيل الآن..."
                        b.btnRecordToggle.text = "إيقاف وحفظ الفيديو"
                        b.btnRecordToggle.setBackgroundResource(R.drawable.bg_btn_glass)
                        b.homeTimerText.setTextColor(Color.parseColor("#FF6B7A"))
                    }
                    RecordPhase.COUNTDOWN -> {
                        b.homeRecDot.visibility = View.VISIBLE
                        b.homeStatusText.text = "استعد — يبدأ خلال ${st.countdownSec}"
                        b.btnRecordToggle.text = "إلغاء"
                    }
                    RecordPhase.SAVING -> {
                        b.homeRecDot.visibility = View.GONE
                        b.homeStatusText.text = "جاري حفظ الفيديو..."
                        b.btnRecordToggle.text = "جاري الحفظ..."
                    }
                    RecordPhase.ERROR -> {
                        b.homeRecDot.visibility = View.GONE
                        b.homeStatusText.text = st.message.ifBlank { "حدث خطأ" }
                        b.btnRecordToggle.text = "بدء التسجيل الآن"
                        b.btnRecordToggle.setBackgroundResource(R.drawable.bg_btn_record)
                        b.homeTimerText.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.gold_bright))
                        if (st.message.isNotBlank()) toast(st.message)
                    }
                    RecordPhase.IDLE -> {
                        b.homeRecDot.visibility = View.GONE
                        b.homeStatusText.text = if (st.lastSavedName.isNotBlank()) {
                            "تم الحفظ: ${st.lastSavedName}"
                        } else {
                            "جاهز للتسجيل بأداء سلس"
                        }
                        b.btnRecordToggle.text = "بدء التسجيل الآن"
                        b.btnRecordToggle.setBackgroundResource(R.drawable.bg_btn_record)
                        b.homeTimerText.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.gold_bright))
                        if (st.lastSavedName.isNotBlank()) refreshGallery()
                    }
                }
            }
        }
    }

    private fun setupGallery() {
        galleryAdapter = VideoGalleryAdapter(
            scope = lifecycleScope,
            onPlay = { showVideoPlayer(it) },
            onShare = { shareVideo(it) },
            onRename = { showRenameDialog(it) },
            onDelete = { showDeleteDialog(it) }
        )
        b.galleryRecycler.layoutManager = LinearLayoutManager(this)
        b.galleryRecycler.adapter = galleryAdapter
    }

    private fun refreshGallery() {
        lifecycleScope.launch {
            val list = VideoGalleryRepo.listVideos(this@MainActivity)
            galleryAdapter.submit(list)
            b.galleryHeaderText.text = "معرض الفيديوهات (${list.size})"
            b.galleryEmptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            b.galleryRecycler.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun showVideoPlayer(item: VideoItem) {
        val videoView = VideoView(this).apply {
            setVideoURI(item.uri)
            val ctrl = MediaController(this@MainActivity)
            ctrl.setAnchorView(this)
            setMediaController(ctrl)
            setOnPreparedListener { start() }
        }
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setView(videoView)
            .setPositiveButton("إغلاق") { d, _ ->
                videoView.stopPlayback()
                d.dismiss()
            }
            .show()
    }

    private fun shareVideo(item: VideoItem) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, item.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "مشاركة الفيديو"))
        } catch (_: Throwable) {
            toast("تعذرت المشاركة")
        }
    }

    private fun showRenameDialog(item: VideoItem) {
        val input = EditText(this).apply {
            setText(item.title)
            setTextColor(Color.WHITE)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("تغيير اسم الفيديو")
            .setView(input)
            .setPositiveButton("حفظ") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    lifecycleScope.launch {
                        val ok = VideoGalleryRepo.renameVideo(this@MainActivity, item, newName)
                        toast(if (ok) "تم تغيير الاسم ✓" else "تعذر تغيير الاسم")
                        refreshGallery()
                    }
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showDeleteDialog(item: VideoItem) {
        AlertDialog.Builder(this)
            .setTitle("حذف الفيديو")
            .setMessage("هل تريد حذف \"${item.title}\" نهائياً؟")
            .setPositiveButton("حذف") { _, _ ->
                lifecycleScope.launch {
                    val ok = VideoGalleryRepo.deleteVideo(this@MainActivity, item)
                    toast(if (ok) "تم حذف الفيديو" else "تعذر الحذف")
                    refreshGallery()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        AlertDialog.Builder(this)
            .setTitle("يتوفر تحديث جديد (${info.displayVersion})")
            .setMessage(info.changelog)
            .setCancelable(!info.mandatory)
            .setPositiveButton("تحديث الآن") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                } catch (_: Throwable) {
                    toast("تعذر فتح رابط التحديث")
                }
            }
            .apply {
                if (!info.mandatory) {
                    setNegativeButton("لاحقاً", null)
                }
            }
            .show()
    }

    private fun ensurePermsAndStartRecord() {
        val needed = mutableListOf<String>()
        if (AppSettings.getAudioMode(this) != AppSettings.AUDIO_NONE &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        if (needed.isNotEmpty()) {
            pendingRecordAfterPerms = true
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            launchScreenCapturePrompt()
        }
    }

    private fun requestStorageIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun launchScreenCapturePrompt() {
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
        } catch (_: Throwable) {
            toast("تعذر فتح نافذة إذن تسجيل الشاشة")
        }
    }

    private fun canDrawOverlaysSafe(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AlertDialog.Builder(this)
                .setTitle("إذن الزر العائم")
                .setMessage("لتشغيل زر التحكم العائم فوق لعبة PUBG، يرجى تفعيل خيار «الظهور فوق التطبيقات الأخرى» لتطبيق ROCK STUDIO.")
                .setPositiveButton("فتح الإعدادات") { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    } catch (_: Throwable) {
                        toast("افتح إعدادات التطبيقات وفعّل الظهور فوق التطبيقات")
                    }
                }
                .setNegativeButton("لاحقاً", null)
                .show()
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
