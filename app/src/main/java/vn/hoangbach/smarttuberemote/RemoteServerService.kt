package vn.hoangbach.smarttuberemote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

class RemoteServerService : Service() {
    companion object {
        const val PORT = 8765
        const val CHANNEL_ID = "smarttube_remote_srv"
        @Volatile var isRunning = false
        lateinit var lounge: LoungeClient
    }

    private var server: WebServer? = null

    override fun onCreate() {
        super.onCreate()
        lounge = LoungeClient(applicationContext)
        startForegroundNotif()
        startServer()
    }

    private fun startForegroundNotif() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "SmartTube Remote Server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val ip = QrUtils.getLocalIp()
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SmartTube Remote TV đang chạy")
            .setContentText("Mở trên điện thoại: http://$ip:$PORT")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        startForeground(101, notif)
    }

    private fun startServer() {
        try {
            server = WebServer(PORT)
            server?.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            isRunning = true
            Thread { if (lounge.paired) lounge.bindHandshake() }.start()
        } catch (_: Exception) {
            isRunning = false
        }
    }

    override fun onDestroy() {
        server?.stop()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private inner class WebServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri
            val parms = session.parms
            val lanUrl = "http://${QrUtils.getLocalIp()}:$PORT"

            return when (uri) {
                "/" -> {
                    val html = assets.open("remote.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                    newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
                }
                "/api/state" -> {
                    val obj = JSONObject().apply {
                        put("paired", lounge.paired)
                        put("connected", lounge.connected)
                        put("screenName", lounge.screenName)
                        put("volume", lounge.getVolumePercent())
                        put("lastError", lounge.lastError)
                        put("lanUrl", lanUrl)
                        put("currentIndex", lounge.currentIndex)
                        put("currentTitle", lounge.currentTitle)
                        put("waitingForQueue", lounge.waitingForQueue)
                        put("queue", lounge.getQueue())
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", obj.toString())
                }
                "/api/pair" -> {
                    val code = parms["code"].orEmpty()
                    val ok = lounge.pair(code)
                    val obj = JSONObject().apply {
                        put("ok", ok)
                        put("error", lounge.lastError)
                        put("screenName", lounge.screenName)
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", obj.toString())
                }
                "/api/disconnect" -> {
                    lounge.disconnect()
                    newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
                }
                "/api/search" -> {
                    val q = parms["q"].orEmpty()
                    val data = lounge.searchYouTube(q)
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", data)
                }
                "/api/control" -> {
                    val action = parms["action"].orEmpty()
                    val value = parms["value"].orEmpty()
                    val ok = when (action) {
                        "play" -> lounge.sendLoungeCommand(mapOf("req0__sc" to "play"))
                        "pause" -> lounge.sendLoungeCommand(mapOf("req0__sc" to "pause"))
                        "stop" -> {
                            val a = lounge.sendLoungeCommand(mapOf("req0__sc" to "pause"))
                            if (a) lounge.sendLoungeCommand(mapOf("req0__sc" to "seekTo", "req0_newTime" to "0"))
                            a
                        }
                        "next" -> { val n = lounge.currentIndex + 1; if (n < lounge.getQueue().length()) lounge.playFromQueueIndex(n) else { lounge.pauseAndWaitForQueue(); true } }
                        "previous" -> lounge.sendLoungeCommand(mapOf("req0__sc" to "previous"))
                        "volume" -> lounge.setVolumePercent(value.toIntOrNull() ?: 60)
                        "play_video" -> lounge.playVideoSmart(value)
                        "add" -> lounge.sendLoungeCommand(mapOf("req0__sc" to "addVideo", "req0_videoId" to value))
                        else -> false
                    }
                    val obj = JSONObject().apply {
                        put("ok", ok)
                        put("error", lounge.lastError)
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", obj.toString())
                }
                "/api/queue" -> {
                    val contentLen = session.headers["content-length"]?.toIntOrNull() ?: 0
                    val bodyStr = if (contentLen > 0) {
                        val buf = ByteArray(contentLen)
                        var readTotal = 0
                        while (readTotal < contentLen) {
                            val r = session.inputStream.read(buf, readTotal, contentLen - readTotal)
                            if (r <= 0) break
                            readTotal += r
                        }
                        String(buf, 0, readTotal, Charsets.UTF_8)
                    } else {
                        val files = HashMap<String, String>()
                        try { session.parseBody(files) } catch (_: Exception) {}
                        files["postData"].orEmpty()
                    }
                    val reqObj = try { JSONObject(bodyStr) } catch (_: Exception) { JSONObject() }
                    val action = reqObj.optString("action", "")
                    val q = lounge.getQueue()
                    when (action) {
                        "play_now" -> {
                            val it = reqObj.optJSONObject("item")
                            if (it != null) {
                                val at = (lounge.currentIndex + 1).coerceAtLeast(0).coerceAtMost(q.length())
                                val nextArr = insertAt(q, at, it)
                                lounge.saveQueue(nextArr)
                                lounge.playFromQueueIndex(at)
                            }
                        }
                        "add_next" -> {
                            val it = reqObj.optJSONObject("item")
                            if (it != null) {
                                val at = (lounge.currentIndex + 1).coerceAtLeast(0).coerceAtMost(q.length())
                                val nextArr = insertAt(q, at, it)
                                lounge.saveQueue(nextArr)
                                if (lounge.waitingForQueue || lounge.currentIndex < 0) {
                                    lounge.playFromQueueIndex(at)
                                } else if (lounge.connected) {
                                    lounge.sendLoungeCommand(mapOf("req0__sc" to "addVideo", "req0_videoId" to it.optString("id", "")))
                                }
                            }
                        }
                        "add_end" -> {
                            val it = reqObj.optJSONObject("item")
                            if (it != null) {
                                val newIdx = q.length()
                                q.put(it)
                                lounge.saveQueue(q)
                                if (lounge.waitingForQueue || lounge.currentIndex < 0) {
                                    lounge.playFromQueueIndex(newIdx)
                                }
                            }
                        }
                        "play_index" -> {
                            val idx = reqObj.optInt("index", -1)
                            lounge.playFromQueueIndex(idx)
                        }
                        "move" -> {
                            val idx = reqObj.optInt("index", -1)
                            val delta = reqObj.optInt("delta", 0)
                            val j = idx + delta
                            if (idx in 0 until q.length() && j in 0 until q.length()) {
                                val tmp = q.get(idx)
                                q.put(idx, q.get(j))
                                q.put(j, tmp)
                                if (lounge.currentIndex == idx) lounge.currentIndex = j
                                else if (lounge.currentIndex == j) lounge.currentIndex = idx
                                lounge.saveQueue(q)
                            }
                        }
                        "remove" -> {
                            val idx = reqObj.optInt("index", -1)
                            if (idx in 0 until q.length()) {
                                val nextArr = removeAt(q, idx)
                                lounge.saveQueue(nextArr)
                                if (nextArr.length() == 0) {
                                    lounge.currentIndex = -1
                                    lounge.pauseAndWaitForQueue()
                                } else if (idx < lounge.currentIndex) {
                                    lounge.currentIndex--
                                } else if (idx == lounge.currentIndex) {
                                    lounge.currentIndex = lounge.currentIndex.coerceAtMost(nextArr.length() - 1)
                                }
                            }
                        }
                        "clear" -> {
                            lounge.saveQueue(JSONArray())
                            lounge.currentIndex = -1
                            lounge.pauseAndWaitForQueue()
                        }
                    }
                    val resp = JSONObject().apply {
                        put("ok", true)
                        put("queue", lounge.getQueue())
                        put("currentIndex", lounge.currentIndex)
                        put("currentTitle", lounge.currentTitle)
                        put("waitingForQueue", lounge.waitingForQueue)
                    }
                    newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", resp.toString())
                }
                else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
            }
        }

        private fun insertAt(arr: JSONArray, pos: Int, item: JSONObject): JSONArray {
            val res = JSONArray()
            for (i in 0 until arr.length()) {
                if (i == pos) res.put(item)
                res.put(arr.get(i))
            }
            if (pos >= arr.length()) res.put(item)
            return res
        }

        private fun removeAt(arr: JSONArray, pos: Int): JSONArray {
            val res = JSONArray()
            for (i in 0 until arr.length()) {
                if (i != pos) res.put(arr.get(i))
            }
            return res
        }
    }
}
