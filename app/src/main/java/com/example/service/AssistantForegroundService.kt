package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

private const val TAG = "AssistantFgService"
private const val CHANNEL_ID = "amai_assistant_channel"
private const val NOTIFICATION_ID = 9401

class AssistantForegroundService : Service() {
  private var windowManager: WindowManager? = null
  private var overlayView: View? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        removeOverlayBubble()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_UPDATE_OVERLAY -> {
        val showOverlay = intent.getBooleanExtra(EXTRA_SHOW_OVERLAY, false)
        startForegroundCompat()
        if (showOverlay) showOverlayBubble() else removeOverlayBubble()
        return START_STICKY
      }
      else -> {
        startForegroundCompat()
        val showOverlay = intent?.getBooleanExtra(EXTRA_SHOW_OVERLAY, false) ?: false
        if (showOverlay) showOverlayBubble() else removeOverlayBubble()
        return START_STICKY
      }
    }
  }

  override fun onDestroy() {
    removeOverlayBubble()
    super.onDestroy()
  }

  private fun startForegroundCompat() {
    val notification = buildNotification()
    val hasMicPermission =
      androidx.core.content.ContextCompat.checkSelfPermission(
        this,
        android.Manifest.permission.RECORD_AUDIO,
      ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasMicPermission) {
      Log.w(TAG, "RECORD_AUDIO not granted; cannot start microphone foreground service on Android 14+.")
      stopSelf()
      return
    }

    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
      } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        startForeground(NOTIFICATION_ID, notification)
      } else {
        stopSelf()
      }
    } catch (e: Exception) {
      Log.w(TAG, "Foreground service start blocked (${e.javaClass.simpleName}): ${e.message}")
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        try {
          startForeground(NOTIFICATION_ID, notification)
        } catch (_: Exception) {
          stopSelf()
        }
      } else {
        stopSelf()
      }
    }
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val channel =
        NotificationChannel(
          CHANNEL_ID,
          getString(R.string.fg_channel_name),
          NotificationManager.IMPORTANCE_LOW,
        ).apply {
          description = getString(R.string.fg_channel_desc)
          setShowBadge(false)
        }
      manager.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(): Notification {
    val openIntent =
      Intent(this, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        putExtra(EXTRA_START_LISTENING, true)
      }
    val openPendingIntent =
      PendingIntent.getActivity(
        this,
        0,
        openIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stopIntent = Intent(this, AssistantForegroundService::class.java).setAction(ACTION_STOP)
    val stopPendingIntent =
      PendingIntent.getService(
        this,
        1,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_tile_amai)
      .setContentTitle(getString(R.string.fg_notification_title))
      .setContentText(getString(R.string.fg_notification_text))
      .setOngoing(true)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setContentIntent(openPendingIntent)
      .addAction(0, getString(R.string.fg_action_open), openPendingIntent)
      .addAction(0, getString(R.string.fg_action_stop), stopPendingIntent)
      .build()
  }

  private fun showOverlayBubble() {
    if (overlayView != null || !Settings.canDrawOverlays(this)) return
    try {
      val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
      windowManager = wm
      val density = resources.displayMetrics.density
      val sizePx = (58 * density).toInt()

      val bubble =
        FrameLayout(this).apply {
          background =
            GradientDrawable(
              GradientDrawable.Orientation.TL_BR,
              intArrayOf(Color.parseColor("#00D4FF"), Color.parseColor("#8B5CF6")),
            ).apply {
              shape = GradientDrawable.OVAL
              setStroke((2 * density).toInt(), Color.parseColor("#E0F2FE"))
            }
          elevation = 12 * density
        }

      val label =
        TextView(this).apply {
          text = "AM"
          setTextColor(Color.WHITE)
          textSize = 15f
          gravity = Gravity.CENTER
          typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
      bubble.addView(label, FrameLayout.LayoutParams(sizePx, sizePx))

      val layoutType =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
          @Suppress("DEPRECATION")
          WindowManager.LayoutParams.TYPE_PHONE
        }

      val params =
        WindowManager.LayoutParams(
          sizePx,
          sizePx,
          layoutType,
          WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
          PixelFormat.TRANSLUCENT,
        ).apply {
          gravity = Gravity.TOP or Gravity.START
          x = (20 * density).toInt()
          y = (220 * density).toInt()
        }

      var initialX = 0
      var initialY = 0
      var initialTouchX = 0f
      var initialTouchY = 0f
      var moved = false

      bubble.setOnTouchListener { v, event ->
        when (event.action) {
          MotionEvent.ACTION_DOWN -> {
            initialX = params.x
            initialY = params.y
            initialTouchX = event.rawX
            initialTouchY = event.rawY
            moved = false
            true
          }
          MotionEvent.ACTION_MOVE -> {
            val dx = (event.rawX - initialTouchX).toInt()
            val dy = (event.rawY - initialTouchY).toInt()
            if (kotlin.math.abs(dx) > 8 || kotlin.math.abs(dy) > 8) moved = true
            params.x = initialX + dx
            params.y = initialY + dy
            wm.updateViewLayout(v, params)
            true
          }
          MotionEvent.ACTION_UP -> {
            if (!moved) {
              v.performClick()
              val launch =
                Intent(this, MainActivity::class.java).apply {
                  addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                  putExtra(EXTRA_START_LISTENING, true)
                }
              startActivity(launch)
            }
            true
          }
          else -> false
        }
      }

      wm.addView(bubble, params)
      overlayView = bubble
    } catch (e: Exception) {
      Log.e(TAG, "Failed to attach floating overlay orb", e)
    }
  }

  private fun removeOverlayBubble() {
    val view = overlayView ?: return
    try {
      windowManager?.removeView(view)
    } catch (_: Exception) {
    } finally {
      overlayView = null
    }
  }

  companion object {
    const val ACTION_START = "com.example.action.START_ASSISTANT_FG"
    const val ACTION_STOP = "com.example.action.STOP_ASSISTANT_FG"
    const val ACTION_UPDATE_OVERLAY = "com.example.action.UPDATE_OVERLAY"
    const val EXTRA_SHOW_OVERLAY = "extra_show_overlay"
    const val EXTRA_START_LISTENING = "extra_start_listening"

    fun syncService(context: Context, enabled: Boolean, showOverlay: Boolean) {
      try {
        if (!enabled) {
          context.stopService(Intent(context, AssistantForegroundService::class.java))
          return
        }
        val hasMic =
          androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO,
          ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasMic) {
          Log.w(TAG, "Skipping foreground service start until Microphone permission is granted.")
          return
        }
        val intent =
          Intent(context, AssistantForegroundService::class.java).apply {
            action = ACTION_UPDATE_OVERLAY
            putExtra(EXTRA_SHOW_OVERLAY, showOverlay)
          }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (e: Exception) {
        Log.e(TAG, "Unable to sync foreground service", e)
      }
    }
  }
}
