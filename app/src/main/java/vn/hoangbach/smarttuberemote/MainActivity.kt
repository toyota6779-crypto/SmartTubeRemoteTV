package vn.hoangbach.smarttuberemote

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private lateinit var tvStatus: TextView
    private lateinit var btnOverlay: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val srvIntent = Intent(this, RemoteServerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(srvIntent)
        } else {
            startService(srvIntent)
        }

        val url = "http://${QrUtils.getLocalIp()}:${RemoteServerService.PORT}"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0d1016"))
            setPadding(48, 36, 48, 36)
        }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#151923"))
        }
        val qrView = ImageView(this).apply {
            setImageBitmap(QrUtils.generateQrBitmap(url, 380))
        }
        val urlText = TextView(this).apply {
            text = url
            textSize = 18f
            setTextColor(Color.parseColor("#38bdf8"))
            setPadding(0, 14, 0, 0)
        }
        left.addView(qrView, LinearLayout.LayoutParams(340, 340))
        left.addView(urlText)

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 12, 12, 12)
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logoIv = ImageView(this).apply {
            setImageResource(R.drawable.app_logo_tv)
        }
        titleRow.addView(logoIv, LinearLayout.LayoutParams(68, 68).apply { setMargins(0, 0, 16, 0) })
        val title = TextView(this).apply {
            text = "SmartTube Remote TV"
            textSize = 28f
            setTextColor(Color.WHITE)
        }
        titleRow.addView(title)
        val sub = TextView(this).apply {
            text = "Quét mã QR bằng điện thoại cùng Wi-Fi để chọn bài, lọc nhạc và điều khiển SmartTube / YouTube."
            textSize = 16f
            setTextColor(Color.parseColor("#94a3b8"))
            setPadding(0, 10, 0, 18)
        }
        tvStatus = TextView(this).apply {
            text = "Máy chủ đang chạy trên cổng ${RemoteServerService.PORT}"
            textSize = 15f
            setTextColor(Color.parseColor("#22c55e"))
            setPadding(0, 0, 0, 22)
        }

        btnOverlay = Button(this).apply {
            text = "Bật QR nổi góc màn hình"
            setOnClickListener { toggleOverlay() }
        }
        val btnSmartTube = Button(this).apply {
            text = "Mở SmartTube"
            setOnClickListener { openAnyApp(listOf("org.smarttube.stable","org.smarttube.beta","com.teamsmart.videomanager.tv","com.liskovsoft.smarttubetv","com.liskovsoft.smarttubetv.beta","org.smarttube.fdroid"), "SmartTube") }
        }
        val btnYouTube = Button(this).apply {
            text = "Mở YouTube TV"
            setOnClickListener { openAnyApp(listOf("com.google.android.youtube.tv","com.google.android.youtube","com.amazon.firetv.youtube"), "YouTube TV") }
        }

        right.addView(titleRow)
        right.addView(sub)
        right.addView(tvStatus)
        val blp = LinearLayout.LayoutParams(420, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, 0, 0, 14)
        }
        right.addView(btnOverlay, blp)
        right.addView(btnSmartTube, blp)
        right.addView(btnYouTube, blp)
        val credit = TextView(this).apply {
            text = "Tác giả: Thanh Nguyễn  •  ĐT: 0922336779 - 0923236779"
            textSize = 14f
            setTextColor(Color.parseColor("#94a3b8"))
            setPadding(0, 16, 0, 0)
        }
        right.addView(credit)

        root.addView(left)
        root.addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        setContentView(root)
    }

    private fun toggleOverlay() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Cấp quyền Hiển thị trên ứng dụng khác cho SmartTube Remote TV", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val it = Intent(this, QrOverlayService::class.java)
        if (QrOverlayService.isShowing) {
            stopService(it)
            btnOverlay.text = "Bật QR nổi góc màn hình"
        } else {
            startService(it)
            btnOverlay.text = "Tắt QR nổi góc màn hình"
        }
    }

    private fun openAnyApp(pkgs: List<String>, label: String) {
        for (pkg in pkgs) {
            val intent = packageManager.getLeanbackLaunchIntentForPackage(pkg)
                ?: packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                startActivity(intent)
                return
            }
        }
        Toast.makeText(this, "Không tìm thấy $label trên TV", Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        btnOverlay.text = if (QrOverlayService.isShowing) "Tắt QR nổi góc màn hình" else "Bật QR nổi góc màn hình"
    }
}
