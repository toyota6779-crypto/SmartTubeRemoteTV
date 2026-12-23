package vn.hoangbach.smarttuberemote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val srv = Intent(context, RemoteServerService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(srv)
            } else {
                context.startService(srv)
            }
        } catch (_: Exception) {
        }
    }
}
