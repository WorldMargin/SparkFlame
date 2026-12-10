// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.app.provider

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.worldmargin.autospark.BuildConfig
import com.worldmargin.autospark.app.config.ConfigStore
import java.util.Calendar

/**
 * 定时自启（v2，2026-11-26 实测验证通过）：
 *
 * 关键链路（缺一不可）：
 *   1. [AlarmManager.setAlarmClock] 定点唤醒本模块的 [WakeReceiver]
 *      —— setAndAllowWhileIdle 在 vivo 上会被冻结；setAlarmClock 是最高优先级闹钟，实测准点投递
 *   2. WakeReceiver 用 contentResolver.getType 调抖音 exported provider，把抖音进程 fork 起来
 *      —— provider 调用不受 BAL 限制；不再从外部 startActivity（会被静默丢弃）
 *   3. fork 后发 [ConfigContract.ACTION_AUTO_WAKE_FIRE] 广播（带时间戳）给抖音进程的注入代码
 *      —— 标记"本轮是 alarm 自启"，超 3 分钟视为残留丢弃
 *   4. 注入代码 scheduleOnAppStart 跑一轮续火花（纯后台，不启动 Activity），
 *      跑完若用户没在用抖音（无可见 Activity）则自杀进程省电，
 *      保证下次 fork 出的是全新进程（注入 hook 必然重新跑）
 *
 * 不启动任何 Activity —— 亮屏/息屏都能续，不打断用户刷抖音。
 * 不"打开 app 补跑" —— 用户明确要求禁止。
 */
object AutoWakeScheduler {
    const val ACTION_WAKE = "com.worldmargin.autospark.action.AUTO_WAKE"
    private const val REQ_WAKE = 0xA17E
    private const val JOB_ID = 0xA180
    /** 激进：15 分钟一次机会窗口；保守：2 小时一次（只兜底重排，低耗电）。 */
    private const val JOB_INTERVAL_AGGRESSIVE = 15 * 60 * 1000L
    private const val JOB_INTERVAL_CONSERVATIVE = 2 * 60 * 60 * 1000L

    /**
     * 宿主包名（运行时解析）：本类跑在模块 App 进程，context.packageName 是模块包名，
     * 不能当宿主用。从构建期注入的 [BuildConfig.HOST_PACKAGES] 里挑一个设备上真实装了的：
     * 两个都装时优先构建期默认的 [BuildConfig.HOST_PACKAGE]，都没装返回 null。
     */
    private fun resolveHostPackage(context: Context): String? {
        val candidates =
            BuildConfig.HOST_PACKAGES.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .ifEmpty { listOf(BuildConfig.HOST_PACKAGE) }
        fun isInstalled(pkg: String): Boolean =
            runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
        if (BuildConfig.HOST_PACKAGE in candidates && isInstalled(BuildConfig.HOST_PACKAGE)) {
            return BuildConfig.HOST_PACKAGE
        }
        return candidates.firstOrNull { isInstalled(it) }
    }

    /** 按当前宿主包名拼 exported provider URI（主进程优先），调用即可 fork 宿主进程。 */
    private fun douyinUris(context: Context): List<String> {
        val host = resolveHostPackage(context) ?: BuildConfig.HOST_PACKAGE
        return listOf(
            "content://$host.depths.pre.load",
            "content://$host.provider",
        )
    }

    /** 按配置重排闹钟；开关关闭时取消。UI 的开关/时间选择器调用此方法。 */
    fun reschedule(context: Context) {
        val config = ConfigStore.load(context)
        if (!config.autoWakeEnabled) {
            cancel(context)
            return
        }
        // 保守：用用户设定的时刻；激进：固定 00:01 拉起，之后靠各种唤醒窗口重试。
        val wakeMinute = if (config.autoWakeAggressive) 1 else config.autoWakeMinute
        scheduleAlarm(context, wakeMinute)
        scheduleJob(context, config.autoWakeAggressive)
    }

    /**
     * 兜底 Job（每 15 分钟）：只重排 alarm，绝不 fork 抖音、不发自启标记。
     * 作用有二：
     *   1. alarm 因系统原因被清掉时，下个窗口自动重排，避免"一次漏触发=永久停摆"
     *   2. setPersisted(true) → 开机后系统自动恢复 Job，进而重排 alarm（无需 BootReceiver）
     * 用同一个 PendingIntent 重复 setAlarmClock 是覆盖，不会重复触发。
     */
    private fun scheduleJob(
        context: Context,
        aggressive: Boolean,
    ) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        // 策略切换时周期会变：先取消旧 Job 再按新间隔重设
        runCatching { js.cancel(JOB_ID) }
        val interval = if (aggressive) JOB_INTERVAL_AGGRESSIVE else JOB_INTERVAL_CONSERVATIVE
        val job =
            JobInfo
                .Builder(JOB_ID, ComponentName(context, AlarmKeepAliveJob::class.java))
                .setPeriodic(interval)
                .setPersisted(true)
                .build()
        runCatching { js.schedule(job) }
    }

    private fun scheduleAlarm(
        context: Context,
        minuteOfDay: Int,
    ) {
        val now = Calendar.getInstance()
        val due =
            Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
                set(Calendar.MINUTE, minuteOfDay % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
        if (due.timeInMillis <= now.timeInMillis) due.add(Calendar.DAY_OF_YEAR, 1)
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val showPi =
            PendingIntent.getActivity(
                context,
                REQ_WAKE + 1,
                Intent(context, com.worldmargin.autospark.app.ui.settings.SparkSettingsActivity::class.java),
                flags(),
            )
        runCatching { am.setAlarmClock(AlarmManager.AlarmClockInfo(due.timeInMillis, showPi), wakePendingIntent(context)) }
            .onFailure { android.util.Log.e("SparkWake", "setAlarmClock 失败", it) }
    }

    private fun cancel(context: Context) {
        runCatching {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(wakePendingIntent(context))
        }
        runCatching {
            (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler)?.cancel(JOB_ID)
        }
    }

    private fun flags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

    private fun wakePendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQ_WAKE,
            Intent(context, WakeReceiver::class.java).setAction(ACTION_WAKE),
            flags(),
        )

    /**
     * 真正干活：fork 抖音进程 + 发自启标记广播。
     * 保守策略由 [WakeReceiver]（alarm）调用；激进策略由 [AlarmKeepAliveJob] 调用。
     */
    internal fun fireWake(
        app: Context,
        source: String,
    ): Boolean {
        // 保住唤醒窗口：短暂活跃期间申请 wake lock 防冻结。
        runCatching {
            val pm = app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "sparkflame:autowake")
                .apply { acquire(60_000L) }
        }

        // provider fork 抖音进程（不受 BAL 限制）。
        var forked = false
        for (uri in douyinUris(app)) {
            if (runCatching { app.contentResolver.getType(Uri.parse(uri)) }.isSuccess) {
                forked = true
                break
            }
        }
        // fork 后发带时间戳的自启标记广播（立即 + 延迟兜底），
        // 注入代码据此判断"本轮是 alarm 自启"，跑完续火花才允许自杀省电。
        fun sendFlag() {
            runCatching {
                app.sendBroadcast(
                    com.worldmargin.autospark.core.CallGuard.stamp(
                        Intent(ConfigContract.ACTION_AUTO_WAKE_FIRE)
                            .setPackage(resolveHostPackage(app) ?: BuildConfig.HOST_PACKAGE)
                            .putExtra("at", System.currentTimeMillis()),
                    ),
                )
            }
        }
        if (forked) {
            sendFlag()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ sendFlag() }, 600)
        }
        val config = ConfigStore.load(app)
        WakeLog.addTrigger(app, source, forked, config.hostAliveAt)
        return forked
    }

    /** alarm 到点：fork 抖音进程 + 发自启标记广播。 */
    class WakeReceiver : BroadcastReceiver() {
        override fun onReceive(
            context: Context?,
            intent: Intent?,
        ) {
            if (context == null || intent?.action != ACTION_WAKE) return
            val app = context.applicationContext
            val config = ConfigStore.load(app)
            if (!config.autoWakeEnabled) return
            if (isRenewedToday(config)) {
                WakeLog.addSkipped(app, "精确闹钟")
            } else {
                fireWake(app, "精确闹钟")
            }
            // 重排下一次（alarm + 兜底 Job）
            reschedule(app)
        }
    }

    /**
     * 兜底 Job（每 15 分钟）：
     * - 保守策略：只重排 alarm，不触发拉起。
     * - 激进策略：过了设定时刻且今天还没成功续火花时，借本次系统唤醒窗口 fork 一轮；
     *   成功续上（sentDays 有今天）后自动停止重试，避免重复发送。
     * 不重新 schedule 自己（避免 15 分钟周期被不断重置）。
     */
    class AlarmKeepAliveJob : JobService() {
        override fun onStartJob(params: JobParameters?): Boolean {
            val app = applicationContext
            val config = ConfigStore.load(app)
            if (!config.autoWakeEnabled) {
                jobFinished(params, false)
                return false
            }
            val wakeMinute = if (config.autoWakeAggressive) 1 else config.autoWakeMinute
            scheduleAlarm(app, wakeMinute)

            if (isPastWakeTime(wakeMinute) && isRenewedToday(config)) {
                // 过点且今天已续：记一条跳过（每天限一条，避免 15 分钟 Job 刷屏）
                WakeLog.addSkippedOncePerDay(app, if (config.autoWakeAggressive) "Job·激进补续" else "Job·兜底")
            } else if (config.autoWakeAggressive && isPastWakeTime(wakeMinute)) {
                fireWake(app, "Job·激进补续")
            }
            jobFinished(params, false)
            return false
        }

        override fun onStopJob(params: JobParameters?): Boolean = false
    }

    /** 当前时间是否已过设定时刻。 */
    internal fun isPastWakeTime(minuteOfDay: Int): Boolean {
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return nowMin >= minuteOfDay
    }

    /** 今天是否已有任意会话成功发送（sentDays 的值是 yyyy-MM-dd）。 */
    internal fun isRenewedToday(config: com.worldmargin.autospark.app.config.SparkConfig): Boolean {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault()).format(java.util.Date())
        return config.sentDays.values.any { it == today }
    }
}
