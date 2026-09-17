package com.aistra.hail.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aistra.hail.HailApp.Companion.app
import com.aistra.hail.app.HailData
import com.aistra.hail.utils.HRecentTasks

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            if (HailData.applyOnCloseRecent || HailData.autoFreezeAfterLock) {
                app.setAutoFreezeService()
            }
            if (HailData.applyOnCloseRecent) {
                HRecentTasks.register()
            }
        }
    }
}

