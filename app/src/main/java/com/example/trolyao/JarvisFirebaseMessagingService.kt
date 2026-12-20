package com.example.trolyao

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class JarvisFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i("JARVIS_FCM", "Refreshed FCM token; ensuring topic subscription.")
        CommandBus.ensureSubscribed(applicationContext)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        if (data.isEmpty()) return

        val parsed = CommandBus.verifySignedCommand(data, BuildConfig.AUTH_TOKEN)
        if (parsed == null) {
            Log.w("JARVIS_FCM", "Rejected invalid or expired FCM command.")
            return
        }

        Log.i("JARVIS_FCM", "Accepted FCM command: cmd=${parsed.cmd} nonce=${parsed.nonce}")
        AssistantService.dispatchRemoteCommand(applicationContext, parsed, source = "FCM")
    }
}
