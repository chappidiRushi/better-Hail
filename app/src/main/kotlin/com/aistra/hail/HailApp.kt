package com.aistra.hail

import android.app.Application
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import com.aistra.hail.app.AppManager
import com.aistra.hail.app.HailData
import com.aistra.hail.services.AutoFreezeService
import com.aistra.hail.utils.HDhizuku
import com.aistra.hail.utils.HTarget

import com.aistra.hail.utils.HRecentTasks
import org.lsposed.hiddenapibypass.HiddenApiBypass

class HailApp : Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        if (HTarget.P) {
            runCatching {
                HiddenApiBypass.addHiddenApiExemptions("L")
            }
        }
        // DirtyDataUpdater.update(app)
        if (!HTarget.S) setAppTheme(HailData.appTheme)
        if (HailData.workingMode.startsWith(HailData.DHIZUKU)) HDhizuku.init()
        if (HailData.applyOnCloseRecent) {
            setAutoFreezeService()
            HRecentTasks.register()
        }
    }

    fun setAutoFreezeService(
        autoFreezeAfterLock: Boolean = HailData.autoFreezeAfterLock,
        applyOnCloseRecent: Boolean = HailData.applyOnCloseRecent,
        context: Context = app
    ) {
        val hasUnfrozenApps = HailData.checkedList.any {
            it.packageName != packageName && it.applicationInfo != null && !AppManager.isAppFrozen(it.packageName) && !it.whitelisted
        }
        val start = (autoFreezeAfterLock && hasUnfrozenApps) || applyOnCloseRecent
        val intent = Intent(app, AutoFreezeService::class.java)
        if (start) {
            setAutoFreezeServiceEnabled(true)
            runCatching { ContextCompat.startForegroundService(context, intent) }
            AutoFreezeService.instance?.updateListeners()
        } else {
            setAutoFreezeServiceEnabled(false)
            runCatching { stopService(intent) }
        }
        if (applyOnCloseRecent) {
            HRecentTasks.register()
        }
    }

    fun setAutoFreezeServiceEnabled(enabled: Boolean) {
        packageManager.setComponentEnabledSetting(
            ComponentName(app, AutoFreezeService::class.java),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
    }

    fun setAppTheme(theme: String) {
        if (HTarget.S) getSystemService<UiModeManager>()!!.setApplicationNightMode(
            when (theme) {
                HailData.THEME_LIGHT -> UiModeManager.MODE_NIGHT_NO
                HailData.THEME_DARK -> UiModeManager.MODE_NIGHT_YES
                else -> UiModeManager.MODE_NIGHT_AUTO
            }
        )
        else AppCompatDelegate.setDefaultNightMode(
            when (theme) {
                HailData.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                HailData.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }


    companion object {
        lateinit var app: HailApp private set
    }
}