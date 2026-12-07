package com.aistra.hail.utils

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.aistra.hail.BuildConfig
import com.aistra.hail.HailApp.Companion.app
import com.aistra.hail.app.AppManager
import com.aistra.hail.app.HailData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

object HRecentTasks {
    private const val CLOSE_DELAY_MS = 5000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val taskMap = ConcurrentHashMap<Int, String>()
    private val lastFrozenTime = ConcurrentHashMap<String, Long>()
    private val pendingCloseJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var isRegistered = false
    private var listenerProxy: Any? = null
    private var atmService: Any? = null

    private var txTaskRemoved: Int = -1
    private var txTaskRemovalStarted: Int = -1
    private var txTaskCreated: Int = -1
    private var txTaskMovedToFront: Int = -1

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (HailData.applyOnCloseRecent) {
            register()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        unregisterInternal(false)
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListener(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        }
    }

    private fun initTransactionCodes(): Boolean {
        if (txTaskRemoved != -1) return true
        val stubClass = runCatching { Class.forName("android.app.ITaskStackListener\$Stub") }.getOrNull()
        txTaskRemoved = getTxCode(stubClass, "TRANSACTION_onTaskRemoved", 10)
        txTaskRemovalStarted = getTxCode(stubClass, "TRANSACTION_onTaskRemovalStarted", 14)
        txTaskCreated = getTxCode(stubClass, "TRANSACTION_onTaskCreated", 9)
        txTaskMovedToFront = getTxCode(stubClass, "TRANSACTION_onTaskMovedToFront", 11)
        HLog.i(
            "HRecentTasks",
            "Resolved tx codes: removed=$txTaskRemoved, removalStarted=$txTaskRemovalStarted, created=$txTaskCreated, movedToFront=$txTaskMovedToFront"
        )
        return true
    }

    private fun getTxCode(stubClass: Class<*>?, fieldName: String, fallback: Int): Int {
        if (stubClass == null) return fallback
        return runCatching {
            val field = if (HTarget.P) {
                HiddenApiBypass.getStaticFields(stubClass).find { it.name == fieldName }
                    ?: stubClass.getDeclaredField(fieldName)
            } else {
                stubClass.getDeclaredField(fieldName)
            }
            field.isAccessible = true
            val code = field.getInt(null)
            if (code > 0) code else fallback
        }.getOrDefault(fallback)
    }

    private val taskStackBinder = object : Binder() {
        override fun getInterfaceDescriptor(): String = "android.app.ITaskStackListener"

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            HLog.i("HRecentTasks", "onTransact code=$code (removalStarted=$txTaskRemovalStarted, removed=$txTaskRemoved)")
            when (code) {
                txTaskRemovalStarted -> {
                    runCatching {
                        data.enforceInterface("android.app.ITaskStackListener")
                        if (data.dataAvail() > 0) {
                            val taskInfo = if (data.readInt() != 0) {
                                ActivityManager.RunningTaskInfo.CREATOR.createFromParcel(data)
                            } else null
                            if (taskInfo != null) {
                                val pkg = extractPackage(taskInfo) ?: taskMap[taskInfo.taskId]
                                HLog.i("HRecentTasks", "onTaskRemovalStarted: taskId=${taskInfo.taskId}, pkg=$pkg")
                                if (pkg != null) {
                                    handleTaskClosed(pkg)
                                }
                            }
                        }
                    }.onFailure { HLog.e(it) }
                    return true
                }

                txTaskRemoved -> {
                    runCatching {
                        data.enforceInterface("android.app.ITaskStackListener")
                        val taskId = data.readInt()
                        val pkg = taskMap.remove(taskId)
                        HLog.i("HRecentTasks", "onTaskRemoved: taskId=$taskId, pkg=$pkg")
                        if (pkg != null) {
                            handleTaskClosed(pkg)
                        }
                    }.onFailure { HLog.e(it) }
                    return true
                }

                txTaskCreated -> {
                    runCatching {
                        data.enforceInterface("android.app.ITaskStackListener")
                        val taskId = data.readInt()
                        val component = if (data.readInt() != 0) {
                            ComponentName.CREATOR.createFromParcel(data)
                        } else null
                        if (component != null && !component.packageName.isNullOrEmpty()) {
                            val pkg = component.packageName
                            taskMap[taskId] = pkg
                            cancelPendingClose(pkg)
                            HLog.i("HRecentTasks", "onTaskCreated: taskId=$taskId, pkg=$pkg")
                        }
                    }.onFailure { HLog.e(it) }
                    return true
                }

                txTaskMovedToFront -> {
                    runCatching {
                        data.enforceInterface("android.app.ITaskStackListener")
                        if (data.dataAvail() > 0) {
                            val taskInfo = if (data.readInt() != 0) {
                                ActivityManager.RunningTaskInfo.CREATOR.createFromParcel(data)
                            } else null
                            if (taskInfo != null) {
                                val pkg = extractPackage(taskInfo)
                                if (pkg != null) {
                                    taskMap[taskInfo.taskId] = pkg
                                    cancelPendingClose(pkg)
                                    HLog.i("HRecentTasks", "onTaskMovedToFront: taskId=${taskInfo.taskId}, pkg=$pkg")
                                }
                            }
                        }
                    }.onFailure { HLog.e(it) }
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun extractPackage(taskInfo: ActivityManager.RunningTaskInfo): String? {
        val realActivity = runCatching {
            val field = taskInfo.javaClass.getField("realActivity")
            field.get(taskInfo) as? ComponentName
        }.getOrNull()
        if (realActivity != null && !realActivity.packageName.isNullOrEmpty()) {
            return realActivity.packageName
        }

        val baseActivity = taskInfo.baseActivity
        if (baseActivity != null && !baseActivity.packageName.isNullOrEmpty()) {
            return baseActivity.packageName
        }

        val topActivity = taskInfo.topActivity
        if (topActivity != null && !topActivity.packageName.isNullOrEmpty()) {
            return topActivity.packageName
        }

        val baseIntent = runCatching {
            val field = taskInfo.javaClass.getField("baseIntent")
            field.get(taskInfo) as? Intent
        }.getOrNull()
        return baseIntent?.component?.packageName ?: baseIntent?.`package`
    }

    private fun cancelPendingClose(pkg: String) {
        pendingCloseJobs.remove(pkg)?.let {
            HLog.i("HRecentTasks", "Cancelled pending close for $pkg because task was created/moved to front")
            it.cancel()
        }
    }

    private fun taskContainsPackage(taskInfo: ActivityManager.RunningTaskInfo, pkg: String): Boolean {
        if (taskInfo.topActivity?.packageName == pkg) return true
        if (taskInfo.baseActivity?.packageName == pkg) return true
        val realActivity = runCatching {
            val field = taskInfo.javaClass.getField("realActivity")
            (field.get(taskInfo) as? ComponentName)?.packageName
        }.getOrNull()
        if (realActivity == pkg) return true
        val baseIntent = runCatching {
            val field = taskInfo.javaClass.getField("baseIntent")
            val intent = field.get(taskInfo) as? Intent
            intent?.component?.packageName ?: intent?.`package`
        }.getOrNull()
        if (baseIntent == pkg) return true
        return false
    }

    private fun isTaskVisible(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        return runCatching {
            val field = taskInfo.javaClass.getField("isVisible")
            field.getBoolean(taskInfo)
        }.getOrElse { false }
    }

    private fun isTaskFocused(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        return runCatching {
            val field = taskInfo.javaClass.getField("isFocused")
            field.getBoolean(taskInfo)
        }.getOrElse { false }
    }

    private fun isTaskRunning(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        val runningField = runCatching {
            val field = taskInfo.javaClass.getField("isRunning")
            field.getBoolean(taskInfo)
        }.getOrNull()
        if (runningField != null) return runningField
        return taskInfo.numActivities > 0
    }

    private fun getRunningTasks(): List<ActivityManager.RunningTaskInfo> {
        val atm = atmService ?: runCatching {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                if (HTarget.Q) asInterface("android.app.IActivityTaskManager", "activity_task")
                else asInterface("android.app.IActivityManager", Context.ACTIVITY_SERVICE)
            } else null
        }.getOrNull()?.also { atmService = it } ?: return emptyList()

        return runCatching {
            val method = atm.javaClass.methods.find { it.name == "getTasks" } ?: return emptyList()
            val args: Array<Any?>? = when (method.parameterTypes.size) {
                1 -> arrayOf(100)
                2 -> arrayOf(100, false)
                3 -> arrayOf(100, false, false)
                4 -> arrayOf(100, false, false, -1)
                else -> null
            }
            if (args != null) {
                @Suppress("UNCHECKED_CAST")
                (method.invoke(atm, *args) as? List<ActivityManager.RunningTaskInfo>) ?: emptyList()
            } else {
                emptyList()
            }
        }.getOrElse {
            HLog.e(it)
            emptyList()
        }
    }

    private fun isProcessInForeground(pkg: String): Boolean {
        val shizukuResult = runCatching {
            val am = asInterface("android.app.IActivityManager", Context.ACTIVITY_SERVICE)
            val method = am.javaClass.methods.find { it.name == "getRunningAppProcesses" } ?: return@runCatching false
            val processes = method.invoke(am) as? List<*> ?: return@runCatching false
            processes.any { proc ->
                if (proc is ActivityManager.RunningAppProcessInfo) {
                    val isFg = proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                            proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                    isFg && proc.pkgList?.contains(pkg) == true
                } else false
            }
        }.getOrNull()

        if (shizukuResult != null) return shizukuResult

        return runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val processes = am?.runningAppProcesses ?: return false
            processes.any { proc ->
                val isFg = proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                        proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                isFg && proc.pkgList?.contains(pkg) == true
            }
        }.getOrElse { false }
    }

    private fun isAppOpened(pkg: String): Boolean {
        // 1. Check UsageStats foreground if permission is granted
        runCatching {
            if (HSystem.checkOpUsageStats(app) && HSystem.isForegroundApp(app, pkg)) {
                HLog.i("HRecentTasks", "isAppOpened: $pkg is in foreground via UsageStats")
                return true
            }
        }

        // 2. Check running tasks from ActivityTaskManager
        val runningTasks = getRunningTasks()
        if (runningTasks.isNotEmpty()) {
            val liveTaskIds = runningTasks.map { it.taskId }.toSet()
            taskMap.keys.retainAll(liveTaskIds)
            runningTasks.forEach { task ->
                val p = extractPackage(task)
                if (p != null) {
                    taskMap[task.taskId] = p
                }
            }

            val topTask = runningTasks.firstOrNull()
            if (topTask != null && taskContainsPackage(topTask, pkg)) {
                HLog.i("HRecentTasks", "isAppOpened: $pkg is in top task (taskId=${topTask.taskId})")
                return true
            }

            val matchingTask = runningTasks.find { taskContainsPackage(it, pkg) }
            if (matchingTask != null) {
                val isVisible = isTaskVisible(matchingTask)
                val isFocused = isTaskFocused(matchingTask)
                val isRunning = isTaskRunning(matchingTask)
                val numActivities = matchingTask.numActivities
                HLog.i(
                    "HRecentTasks",
                    "isAppOpened: found task ${matchingTask.taskId} for $pkg: visible=$isVisible, focused=$isFocused, running=$isRunning, numActivities=$numActivities"
                )
                if (isVisible || isFocused || isRunning || numActivities > 0) {
                    return true
                }
            }
        } else {
            // Fallback: check if taskMap still has this package
            if (taskMap.containsValue(pkg)) {
                HLog.i("HRecentTasks", "isAppOpened: $pkg found in taskMap fallback")
                return true
            }
        }

        // 3. Check running process foreground status
        if (isProcessInForeground(pkg)) {
            HLog.i("HRecentTasks", "isAppOpened: $pkg process is in foreground")
            return true
        }

        HLog.i("HRecentTasks", "isAppOpened: $pkg is NOT opened")
        return false
    }

    private fun handleTaskClosed(pkg: String) {
        if (!HailData.applyOnCloseRecent) {
            HLog.i("HRecentTasks", "applyOnCloseRecent is false, ignoring close for $pkg")
            return
        }
        if (pkg == BuildConfig.APPLICATION_ID) return

        val appInfo = HailData.checkedList.find { it.packageName == pkg }
        if (appInfo == null) {
            HLog.i("HRecentTasks", "$pkg not in checkedList, ignoring")
            return
        }
        if (appInfo.whitelisted) {
            HLog.i("HRecentTasks", "$pkg is whitelisted, ignoring")
            return
        }
        if (AppManager.isAppFrozen(pkg)) {
            HLog.i("HRecentTasks", "$pkg is already frozen, ignoring")
            return
        }

        // Cancel previous pending close job for this package if any
        pendingCloseJobs[pkg]?.cancel()
        HLog.i("HRecentTasks", "Scheduling close check for $pkg in ${CLOSE_DELAY_MS}ms")

        val job = scope.launch {
            delay(CLOSE_DELAY_MS)
            pendingCloseJobs.remove(pkg)

            if (!HailData.applyOnCloseRecent) {
                HLog.i("HRecentTasks", "applyOnCloseRecent is false after delay, ignoring close for $pkg")
                return@launch
            }
            if (AppManager.isAppFrozen(pkg)) {
                HLog.i("HRecentTasks", "$pkg is already frozen after delay, ignoring")
                return@launch
            }
            if (isAppOpened(pkg)) {
                HLog.i("HRecentTasks", "$pkg is still opened after delay, skipping applying working mode")
                return@launch
            }

            val currentAppInfo = HailData.checkedList.find { it.packageName == pkg }
            if (currentAppInfo == null) {
                HLog.i("HRecentTasks", "$pkg is no longer in checkedList, ignoring")
                return@launch
            }
            if (currentAppInfo.whitelisted) {
                HLog.i("HRecentTasks", "$pkg is whitelisted, ignoring")
                return@launch
            }

            val now = System.currentTimeMillis()
            val last = lastFrozenTime[pkg] ?: 0L
            if (now - last < 2000L) {
                HLog.i("HRecentTasks", "Debounce ignoring freeze for $pkg")
                return@launch
            }
            lastFrozenTime[pkg] = now

            HLog.i("HRecentTasks", "Applying working mode to app closed from recent apps: $pkg")
            val success = AppManager.setAppFrozen(pkg, true)
            HLog.i("HRecentTasks", "Applied working mode to $pkg result: $success")
            if (success) {
                app.setAutoFreezeService()
            }
        }
        pendingCloseJobs[pkg] = job
    }

    @Synchronized
    fun register() {
        if (isRegistered) {
            HLog.i("HRecentTasks", "Already registered")
            return
        }
        if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            HLog.i("HRecentTasks", "Shizuku not ready or permission not granted, cannot register yet")
            return
        }
        initTransactionCodes()

        runCatching {
            val atm = if (HTarget.Q) {
                asInterface("android.app.IActivityTaskManager", "activity_task")
            } else {
                asInterface("android.app.IActivityManager", Context.ACTIVITY_SERVICE)
            }
            atmService = atm

            val itaskStackListenerClass = Class.forName("android.app.ITaskStackListener")
            val proxy = Proxy.newProxyInstance(
                itaskStackListenerClass.classLoader,
                arrayOf(itaskStackListenerClass)
            ) { _, method, args ->
                when (method.name) {
                    "asBinder" -> taskStackBinder
                    "equals" -> args?.get(0) === listenerProxy
                    "hashCode" -> taskStackBinder.hashCode()
                    "toString" -> "RecentTaskListenerProxy"
                    else -> null
                }
            }
            listenerProxy = proxy

            val registerMethod = atm.javaClass.getMethod("registerTaskStackListener", itaskStackListenerClass)
            registerMethod.invoke(atm, proxy)
            isRegistered = true
            HLog.i("HRecentTasks", "Successfully registered TaskStackListener for recent apps close detection")

            syncExistingTasks()
        }.onFailure {
            HLog.e(it)
        }
    }

    @Synchronized
    fun unregister() {
        unregisterInternal(true)
    }

    private fun unregisterInternal(callRemote: Boolean) {
        if (!isRegistered) return
        pendingCloseJobs.values.forEach { it.cancel() }
        pendingCloseJobs.clear()
        if (callRemote && listenerProxy != null && atmService != null && Shizuku.pingBinder()) {
            runCatching {
                val itaskStackListenerClass = Class.forName("android.app.ITaskStackListener")
                val unregisterMethod =
                    atmService!!.javaClass.getMethod("unregisterTaskStackListener", itaskStackListenerClass)
                unregisterMethod.invoke(atmService, listenerProxy)
            }.onFailure { HLog.e(it) }
        }
        listenerProxy = null
        atmService = null
        isRegistered = false
        taskMap.clear()
        HLog.i("HRecentTasks", "Unregistered TaskStackListener")
    }

    private fun syncExistingTasks() {
        scope.launch {
            val tasks = getRunningTasks()
            tasks.forEach { task ->
                val pkg = extractPackage(task)
                if (pkg != null) {
                    taskMap[task.taskId] = pkg
                }
            }
            HLog.i("HRecentTasks", "Synced ${taskMap.size} existing tasks")
        }
    }

    private fun asInterface(className: String, original: IBinder): Any = Class.forName("$className\$Stub").run {
        if (HTarget.P) HiddenApiBypass.invoke(this, null, "asInterface", ShizukuBinderWrapper(original))
        else getMethod("asInterface", IBinder::class.java).invoke(null, ShizukuBinderWrapper(original))
    }

    private fun asInterface(className: String, serviceName: String): Any =
        asInterface(className, SystemServiceHelper.getSystemService(serviceName))
}
