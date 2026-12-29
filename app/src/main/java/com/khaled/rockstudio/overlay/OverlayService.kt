package com.khaled.rockstudio.overlay

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.khaled.rockstudio.R
import com.khaled.rockstudio.RockStudioApp
import com.khaled.rockstudio.record.RecordPhase
import com.khaled.rockstudio.record.RecordingStateBus
import com.khaled.rockstudio.record.ScreenRecordService
import com.khaled.rockstudio.ui.CapturePermissionActivity
import com.khaled.rockstudio.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Floating draggable control bubble overlaid above games (PUBG, etc.).
 * Requires SYSTEM_ALERT_WINDOW (TYPE_APPLICATION_OVERLAY on Android 8+).
 */
class OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private lateinit var params: WindowManager.LayoutParams
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var expanded = false
    private var panelActions: LinearLayout? = null
    private var txtTimer: TextView? = null
    private var btnToggleRec: TextView? = null
    private var imgBubbleDot: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        try {
            val notif = buildOverlayNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    OVERLAY_NOTIF_ID,
                    notif,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(OVERLAY_NOTIF_ID, notif)
            }
        } catch (_: Throwable) {
        }

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val inflater = LayoutInflater.from(this)
        rootView = inflater.inflate(R.layout.overlay_bubble, null)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 260
        }

        panelActions = rootView?.findViewById(R.id.overlay_actions)
        txtTimer = rootView?.findViewById(R.id.overlay_timer)
        btnToggleRec = rootView?.findViewById(R.id.overlay_btn_record)
        imgBubbleDot = rootView?.findViewById(R.id.overlay_rec_dot)
        val bubble = rootView?.findViewById<ImageView>(R.id.overlay_bubble_icon)
        val btnHome = rootView?.findViewById<TextView>(R.id.overlay_btn_home)
        val btnClose = rootView?.findViewById<TextView>(R.id.overlay_btn_close)

        btnToggleRec?.setOnClickListener {
            if (RecordingStateBus.isRecording) {
                ScreenRecordService.stop(this)
            } else {
                val permIntent = Intent(this, CapturePermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(permIntent)
            }
            toggleExpanded(false)
        }

        btnHome?.setOnClickListener {
            val homeIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(homeIntent)
            toggleExpanded(false)
        }

        btnClose?.setOnClickListener {
            stopSelf()
        }

        // Smooth drag & tap handling on bubble
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble?.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = initX + dx
                    params.y = initY + dy
                    try {
                        windowManager?.updateViewLayout(rootView, params)
                    } catch (_: Throwable) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        toggleExpanded(!expanded)
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(rootView, params)
        } catch (_: Throwable) {
            stopSelf()
            return
        }

        observeRecordingState()
    }

    private fun toggleExpanded(show: Boolean) {
        expanded = show
        panelActions?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun observeRecordingState() {
        serviceScope.launch {
            RecordingStateBus.state.collect { st ->
                when (st.phase) {
                    RecordPhase.RECORDING -> {
                        val m = st.elapsedSec / 60
                        val s = st.elapsedSec % 60
                        txtTimer?.text = String.format("%02d:%02d", m, s)
                        txtTimer?.visibility = View.VISIBLE
                        imgBubbleDot?.visibility = View.VISIBLE
                        btnToggleRec?.text = "إيقاف وحفظ"
                    }
                    RecordPhase.COUNTDOWN -> {
                        txtTimer?.text = "${st.countdownSec}"
                        txtTimer?.visibility = View.VISIBLE
                        imgBubbleDot?.visibility = View.VISIBLE
                        btnToggleRec?.text = "إيقاف"
                    }
                    RecordPhase.SAVING -> {
                        txtTimer?.text = "..."
                        btnToggleRec?.text = "حفظ..."
                    }
                    else -> {
                        txtTimer?.visibility = View.GONE
                        imgBubbleDot?.visibility = View.GONE
                        btnToggleRec?.text = "بدء التسجيل"
                    }
                }
            }
        }
    }

    private fun buildOverlayNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 10, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, RockStudioApp.CHANNEL_OVERLAY)
            .setSmallIcon(R.drawable.ic_stat_rock)
            .setContentTitle("ROCK STUDIO")
            .setContentText("الزر العائم نشط فوق الألعاب")
            .setContentIntent(pending)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        try {
            if (rootView != null) {
                windowManager?.removeView(rootView)
            }
        } catch (_: Throwable) {
        }
        rootView = null
        super.onDestroy()
    }

    companion object {
        private const val OVERLAY_NOTIF_ID = 2028

        fun start(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                return
            }
            val intent = Intent(context, OverlayService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }
}
