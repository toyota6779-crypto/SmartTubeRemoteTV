package vn.hoangbach.smarttuberemote

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

class LoungeClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("smarttube_remote", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val remoteId: String = prefs.getString("remote_id", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("remote_id", it).apply()
    }

    @Volatile var screenId: String = prefs.getString("screen_id", "") ?: ""
    @Volatile var loungeToken: String = prefs.getString("lounge_token", "") ?: ""
    @Volatile var screenName: String = prefs.getString("screen_name", "") ?: ""
    @Volatile var sid: String = ""
    @Volatile var gsessionId: String = ""
    @Volatile var rid: Int = 1
    @Volatile var ofs: Int = 0
    @Volatile var connected: Boolean = false
    @Volatile var lastError: String = ""
    @Volatile var currentIndex: Int = -1
    @Volatile var currentTitle: String = ""
    @Volatile var waitingForQueue: Boolean = true

    val paired: Boolean
        get() = screenId.isNotEmpty() && loungeToken.isNotEmpty()

    @Synchronized
    fun getQueue(): JSONArray {
        val raw = prefs.getString("master_queue", "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    @Synchronized
    fun saveQueue(arr: JSONArray) {
        prefs.edit().putString("master_queue", arr.toString()).apply()
    }

    fun getVolumePercent(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        return ((cur * 100.0) / max).toInt().coerceIn(0, 100)
    }

    fun setVolumePercent(percent: Int): Boolean {
        val p = percent.coerceIn(0, 100)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = ((p * max) / 100.0).toInt().coerceIn(0, max)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        if (connected) {
            sendLoungeCommand(mapOf("req0__sc" to "setVolume", "req0_volume" to p.toString()))
        }
        return true
    }

    fun pair(rawCode: String): Boolean {
        val code = rawCode.replace(Regex("\\D+"), "")
        if (code.length < 9) {
            lastError = "Mã liên kết chưa đủ 12 số (dạng XXX XXX XXX XXX)."
            return false
        }
        return try {
            val form = FormBody.Builder().add("pairing_code", code).build()
            val req = Request.Builder()
                .url("https://www.youtube.com/api/lounge/pairing/get_screen")
                .post(form)
                .build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    lastError = "Ghép nối thất bại (HTTP ${resp.code}). Kiểm tra mã trên TV."
                    return false
                }
                val json = JSONObject(body)
                val scObj = json.optJSONObject("screen") ?: json
                val sc = scObj.optString("screenId", "")
                val tk = scObj.optString("loungeToken", "")
                val nm = scObj.optString("name", "SmartTube TV")
                if (sc.isEmpty() || tk.isEmpty()) {
                    lastError = "Không lấy được token từ mã TV. Thử lấy mã mới trên SmartTube."
                    return false
                }
                screenId = sc
                loungeToken = tk
                screenName = nm
                prefs.edit()
                    .putString("screen_id", sc)
                    .putString("lounge_token", tk)
                    .putString("screen_name", nm)
                    .apply()
                lastError = ""
                bindHandshake()
                true
            }
        } catch (e: Exception) {
            lastError = "Lỗi mạng: ${e.message}"
            false
        }
    }

    fun disconnect() {
        screenId = ""
        loungeToken = ""
        screenName = ""
        sid = ""
        gsessionId = ""
        connected = false
        lastError = ""
        prefs.edit().remove("screen_id").remove("lounge_token").remove("screen_name").apply()
    }

    @Synchronized
    fun bindHandshake(): Boolean {
        if (!paired) return false
        return try {
            rid = 1
            ofs = 0
            val tok = URLEncoder.encode(loungeToken, "UTF-8")
            val url = "https://www.youtube.com/api/lounge/bc/bind" +
                "?device=REMOTE_CONTROL&id=$remoteId&name=SmartTubeRemoteTV" +
                "&app=youtube-desktop&loungeIdToken=$tok&RID=${rid++}&VER=8&CVER=1"
            val req = Request.Builder()
                .url(url)
                .post("".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val mSid = Regex("""\["c","([^"]+)"""").find(text)?.groupValues?.get(1).orEmpty()
                val mGs = Regex("""\["S","([^"]+)"""").find(text)?.groupValues?.get(1).orEmpty()
                if (mSid.isNotEmpty() && mGs.isNotEmpty()) {
                    sid = mSid
                    gsessionId = mGs
                    connected = true
                    lastError = ""
                    true
                } else {
                    connected = false
                    lastError = "Chưa lấy được phiên bind (HTTP ${resp.code})."
                    false
                }
            }
        } catch (e: Exception) {
            connected = false
            lastError = "Lỗi kết nối Lounge: ${e.message}"
            false
        }
    }

    @Synchronized
    fun sendLoungeCommand(params: Map<String, String>, retry: Boolean = true): Boolean {
        if (!paired) {
            lastError = "Chưa liên kết mã TV."
            return false
        }
        if (!connected && !bindHandshake()) return false
        return try {
            val tok = URLEncoder.encode(loungeToken, "UTF-8")
            val sEnc = URLEncoder.encode(sid, "UTF-8")
            val gEnc = URLEncoder.encode(gsessionId, "UTF-8")
            val url = "https://www.youtube.com/api/lounge/bc/bind" +
                "?device=REMOTE_CONTROL&id=$remoteId&name=SmartTubeRemoteTV" +
                "&app=youtube-desktop&loungeIdToken=$tok&SID=$sEnc&gsessionid=$gEnc&RID=${rid++}&VER=8&CVER=1"
            val fb = FormBody.Builder()
                .add("count", "1")
                .add("ofs", (ofs++).toString())
            params.forEach { (k, v) -> fb.add(k, v) }
            val req = Request.Builder().url(url).post(fb.build()).build()
            http.newCall(req).execute().use { resp ->
                if ((resp.code == 400 || resp.code == 404 || resp.code == 410) && retry) {
                    connected = false
                    if (bindHandshake()) return sendLoungeCommand(params, false)
                }
                resp.isSuccessful
            }
        } catch (e: Exception) {
            connected = false
            lastError = "Lỗi gửi lệnh: ${e.message}"
            false
        }
    }

    fun playVideoSmart(videoId: String): Boolean {
        if (connected && sendLoungeCommand(mapOf("req0__sc" to "setPlaylist", "req0_videoId" to videoId, "req0_currentTime" to "0"))) {
            return true
        }
        // Fallback: mo thang video bang SmartTube / YouTube Intent ngay tren TV
        return try {
            val uri = Uri.parse("https://www.youtube.com/watch?v=$videoId")
            val smartTubePkgs = listOf(
                "org.smarttube.stable",
                "org.smarttube.beta",
                "com.teamsmart.videomanager.tv",
                "com.liskovsoft.smarttubetv",
                "com.liskovsoft.smarttubetv.beta",
                "org.smarttube.fdroid"
            )
            for (pkg in smartTubePkgs) {
                val stIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (stIntent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(stIntent)
                    return true
                }
            }
            val ytIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(ytIntent)
            true
        } catch (e: Exception) {
            lastError = "Không mở được video: ${e.message}"
            false
        }
    }


    fun pauseAndWaitForQueue() {
        waitingForQueue = true
        currentTitle = "Hàng đợi hết — Đang tạm dừng chờ bài mới"
        if (connected) {
            sendLoungeCommand(mapOf("req0__sc" to "pause"))
            sendLoungeCommand(mapOf("req0__sc" to "setAutoplayMode", "req0_autoplayMode" to "DISABLED"))
        }
    }

    fun playFromQueueIndex(index: Int): Boolean {
        val q = getQueue()
        if (index !in 0 until q.length()) {
            pauseAndWaitForQueue()
            return false
        }
        val item = q.getJSONObject(index)
        val vid = item.optString("id", "")
        if (vid.isEmpty()) return false
        currentIndex = index
        currentTitle = item.optString("title", vid)
        waitingForQueue = false
        val ok = playVideoSmart(vid)
        // Chi day truoc dung 1 bai ke tiep trong cua so truot (neu con)
        if (ok && connected && index + 1 < q.length()) {
            val nextVid = q.getJSONObject(index + 1).optString("id", "")
            if (nextVid.isNotEmpty()) {
                sendLoungeCommand(mapOf("req0__sc" to "addVideo", "req0_videoId" to nextVid))
            }
        }
        return ok
    }

    fun searchYouTube(query: String): String {
        return try {
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", JSONObject().apply {
                    put("hl", "vi")
                    put("gl", "VN")
                    put("clientName", "WEB")
                    put("clientVersion", "2.20250101.00.00")
                }))
                put("query", query)
            }.toString()
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() ?: "{}" else "{}"
            }
        } catch (_: Exception) {
            "{}"
        }
    }
}
