package vn.hoangbach.smarttuberemote

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

class QrOverlayService : Service() {
    companion object {
        @Volatile var isShowing = false
    }

    private var wm: WindowManager? = null
    private var root: LinearLayout? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val url = "http://${QrUtils.getLocalIp()}:${RemoteServerService.PORT}"

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(12, 12, 12, 10)
            setBackgroundColor(Color.parseColor("#DD0d1016"))
        }
        val iv = ImageView(this).apply {
            setImageBitmap(QrUtils.generateQrBitmap(url, 180))
        }
        val tv = TextView(this).apply {
            text = "Quét chọn bài"
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(0, 6, 0, 0)
        }
        box.addView(iv, LinearLayout.LayoutParams(160, 160))
        box.addView(tv)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = 24
            y = 24
        }

        try {
            wm?.addView(box, lp)
            root = box
            isShowing = true
        } catch (_: Exception) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        root?.let { try { wm?.removeView(it) } catch (_: Exception) {} }
        root = null
        isShowing = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
