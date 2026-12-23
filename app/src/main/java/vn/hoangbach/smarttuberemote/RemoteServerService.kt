package vn.hoangbach.smarttuberemote

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntentChannel
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntentManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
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
    @Volatile private var keepAlive = true
    @Volatile private var reconnecting = false
    private var reconnectThread: Thread? = null
    private var pollThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        lounge = LoungeClient(applicationContext)
        acquireLocks()
        startForegroundNotif()
        startServer()
        startAutoReconnect()
        startLoungeKeepAlive()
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

    // Tu dong ket noi lai ngam moi 15 giay neu da luu token TV (khong phai nhap lai ma khi thoat app)
    private fun startAutoReconnect() {
        keepAlive = true
        reconnectThread = Thread {
            while (keepAlive) {
                try {
                    if (lounge.paired && !lounge.connected) {
                        lounge.bindHandshake()
                    }
                    Thread.sleep(15000)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                }
            }
        }.apply { isDaemon = true; start() }
    }


    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartTubeRemote::WakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SmartTubeRemote::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
    }

    private fun startLoungeKeepAlive() {
        pollThread = Thread {
            while (keepAlive) {
                try {
                    if (lounge.paired) {
                        val code = lounge.pollLongStreamOnce()
                        if (code == 404) {
                            lounge.bindHandshake()
                            Thread.sleep(2000)
                        } else if (code < 0) {
                            Thread.sleep(4000)
                        }
                    } else {
                        Thread.sleep(3000)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try { Thread.sleep(3000) } catch (_: Exception) { break }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }


    private fun scheduleRevive(delayMs: Long = 3000L) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, RestartReceiver::class.java).apply {
                action = "vn.hoangbach.smarttuberemote.RESTART_SRV"
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else PendingIntent.FLAG_UPDATE_CURRENT
            val pi = PendingIntent.getBroadcast(this, 777, intent, flags)
            val triggerAt = System.currentTimeMillis() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: Exception) {}
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        scheduleRevive(2000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        keepAlive = false
        reconnectThread?.interrupt()
        pollThread?.interrupt()
        releaseLocks()
        server?.stop()
        isRunning = false
        scheduleRevive(3000L)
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
                    // Neu da luu ma TV ma mat phien, tu kich hoat ket noi lai ngam
                    if (lounge.paired && !lounge.connected && !reconnecting) {
                        reconnecting = true
                        Thread { try { lounge.bindHandshake() } finally { reconnecting = false } }.start()
                    }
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
                "/api/reconnect" -> {
                    val ok = if (lounge.paired) lounge.bindHandshake() else false
                    val obj = JSONObject().apply {
                        put("ok", ok)
                        put("connected", lounge.connected)
                        put("error", lounge.lastError)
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
                        "play" -> {
                            lounge.waitingForQueue = false
                            lounge.sendLoungeCommand(mapOf("req0__sc" to "play"))
                        }
                        "pause" -> lounge.sendLoungeCommand(mapOf("req0__sc" to "pause"))
                        "stop" -> {
                            val a = lounge.sendLoungeCommand(mapOf("req0__sc" to "pause"))
                            if (a) lounge.sendLoungeCommand(mapOf("req0__sc" to "seekTo", "req0_newTime" to "0"))
                            a
                        }
                        "next" -> {
                            val n = lounge.currentIndex + 1
                            if (n < lounge.getQueue().length()) lounge.playFromQueueIndex(n)
                            else { lounge.pauseAndWaitForQueue(); true }
                        }
                        "previous" -> {
                            val p = lounge.currentIndex - 1
                            if (p >= 0) lounge.playFromQueueIndex(p)
                            else lounge.sendLoungeCommand(mapOf("req0__sc" to "previous"))
                        }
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
                    // Dung session.parseBody(files) on dinh tren moi trinh duyet (client gui JSON ASCII \uXXXX nen 100% khong vo font UTF-8)
                    val files = HashMap<String, String>()
                    try { session.parseBody(files) } catch (_: Exception) {}
                    val bodyStr = files["postData"].orEmpty()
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
                                } else {
                                    lounge.syncNextVideoToTv()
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
                                } else {
                                    lounge.syncNextVideoToTv()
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
                                lounge.syncNextVideoToTv()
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
                                    lounge.syncNextVideoToTv()
                                } else if (idx == lounge.currentIndex) {
                                    lounge.currentIndex = lounge.currentIndex.coerceAtMost(nextArr.length() - 1)
                                    lounge.syncNextVideoToTv()
                                } else {
                                    lounge.syncNextVideoToTv()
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
