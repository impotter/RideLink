package com.ridelink

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.ridelink.core.RideSession

class RideLinkApp : Application() {
    lateinit var session: RideSession; private set

    override fun onCreate() {
        super.onCreate()
        session = RideSession(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW))
    }

    companion object { const val CHANNEL = "ride" }
}
