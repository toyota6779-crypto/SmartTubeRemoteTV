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
    private val pollHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()
    @Volatile var lastAid: Int = 0
    @Volatile private var lastEndedKey: String = ""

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
    @Volatile var currentIndex: Int = prefs.getInt("current_index", -1)
    @Volatile var currentTitle: String = prefs.getString("current_title", "") ?: ""
    @Volatile var waitingForQueue: Boolean = prefs.getBoolean("waiting_for_queue", true)
    @Volatile var tvNextVideoId: String = ""

    val paired: Boolean
        get() = screenId.isNotEmpty() && loungeToken.isNotEmpty()

    private fun savePlaybackState() {
        prefs.edit()
            .putInt("current_index", currentIndex)
            .putString("current_title", currentTitle)
            .putBoolean("waiting_for_queue", waitingForQueue)
            .apply()
    }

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
        tvNextVideoId = ""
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
            lastAid = 0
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
        if (paired && !connected) bindHandshake()
        if (connected && sendLoungeCommand(mapOf("req0__sc" to "setPlaylist", "req0_videoId" to videoId, "req0_currentTime" to "0"))) {
            return true
        }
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

    // Cua so truot chuan: luon dong bo dung 1 bai ke tiep len SmartTube ma khong cat bai dang hat
    fun syncNextVideoToTv() {
        if (!connected) return
        val q = getQueue()
        val desiredNext = if (currentIndex >= 0 && currentIndex + 1 < q.length()) {
            q.getJSONObject(currentIndex + 1).optString("id", "")
        } else ""
        if (desiredNext == tvNextVideoId) return
        if (tvNextVideoId.isNotEmpty()) {
            sendLoungeCommand(mapOf("req0__sc" to "removeVideo", "req0_videoId" to tvNextVideoId))
            tvNextVideoId = ""
        }
        if (desiredNext.isNotEmpty()) {
            if (sendLoungeCommand(mapOf("req0__sc" to "addVideo", "req0_videoId" to desiredNext))) {
                tvNextVideoId = desiredNext
            }
        }
    }

    fun pauseAndWaitForQueue() {
        waitingForQueue = true
        tvNextVideoId = ""
        currentTitle = "Hàng đợi hết — Đang tạm dừng chờ bài mới"
        savePlaybackState()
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
        tvNextVideoId = ""
        savePlaybackState()
        val ok = playVideoSmart(vid)
        syncNextVideoToTv()
        return ok
    }


    // Giu song phien YouTube Lounge bang GET /bc/bind long-poll (tranh timeout sau ~60 giay)
    fun pollLongStreamOnce(): Int {
        if (!paired) return 0
        if (!connected && !bindHandshake()) return -1
        return try {
            val tok = URLEncoder.encode(loungeToken, "UTF-8")
            val sEnc = URLEncoder.encode(sid, "UTF-8")
            val gEnc = URLEncoder.encode(gsessionId, "UTF-8")
            val url = "https://www.youtube.com/api/lounge/bc/bind" +
                "?device=REMOTE_CONTROL&id=$remoteId&name=SmartTubeRemoteTV" +
                "&app=youtube-desktop&loungeIdToken=$tok&SID=$sEnc&gsessionid=$gEnc" +
                "&VER=8&CVER=1&RID=rpc&TYPE=xmlhttp&CI=0&AID=$lastAid"
            val req = Request.Builder().url(url).get().build()
            pollHttp.newCall(req).execute().use { resp ->
                if (resp.code == 400 || resp.code == 404 || resp.code == 410) {
                    connected = false
                    return 404
                }
                val body = resp.body?.string().orEmpty()
                if (body.isNotEmpty()) {
                    // Cap nhat AID lon nhat tu event stream
                    Regex("""\[(\d+),""").findAll(body).forEach { m ->
                        val v = m.groupValues[1].toIntOrNull()
                        if (v != null && v > lastAid) lastAid = v
                    }
                    // Neu SmartTube bao ket thuc bai (state == 0), tu chuyen bai trong hang doi hoac tam dung
                    if (body.contains(""""state":"0"""") || body.contains(""""state":0""")) {
                        val key = "${currentIndex}_${lastAid}"
                        if (key != lastEndedKey && !waitingForQueue) {
                            lastEndedKey = key
                            val nextIdx = currentIndex + 1
                            if (nextIdx < getQueue().length()) {
                                playFromQueueIndex(nextIdx)
                            } else {
                                pauseAndWaitForQueue()
                            }
                        }
                    }
                }
                200
            }
        } catch (_: java.net.SocketTimeoutException) {
            // Timeout long-poll binh thuong sau 45s -> giu nguyen connected = true de poll lai ngay
            200
        } catch (_: Exception) {
            -1
        }
    }

    fun searchYouTube(query: String): String {
        if (query.trim().isEmpty()) return """{"error":"Từ khóa trống"}"""
        return try {
            val payload = JSONObject().apply {
                put("context", JSONObject().put("client", JSONObject().apply {
                    put("hl", "vi")
                    put("gl", "VN")
                    put("clientName", "WEB")
                    put("clientVersion", "2.20250301.00.00")
                }))
                put("query", query.trim())
            }.toString()
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
                .header("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful && body.startsWith("{")) body
                else JSONObject().put("error", "YouTube trả về HTTP ${resp.code}").toString()
            }
        } catch (e: Exception) {
            JSONObject().put("error", "Lỗi mạng TV: ${e.message ?: "không xác định"}").toString()
        }
    }
}
