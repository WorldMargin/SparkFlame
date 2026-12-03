// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.app.provider

import android.service.quicksettings.TileService
import com.worldmargin.autospark.app.config.ConfigStore

/**
 * 控制中心（Quick Settings）图标。
 *
 * 由 SystemUI 绑定（BIND_QUICK_SETTINGS_TILE），下拉控制中心时系统唤起本进程并回调
 * [onStartListening]。借这个系统级唤醒窗口做一次"今天续了吗"的检查：
 * 过点 + 今天没成功续火花 → fork 抖音补一轮；已续则什么都不做（判重，零打扰）。
 *
 * 这既不常驻耗电，也不依赖 alarm 投递——用户每天下拉几次控制中心就是几次机会。
 */
class WakeTileService : TileService() {
    /** 点击 Tile 也触发一次检查（下拉时 onStartListening 已触发过，这里判重会记 skip）。 */
    override fun onClick() {
        super.onClick()
        checkAndWake()
    }

    override fun onStartListening() {
        super.onStartListening()
        checkAndWake()
    }

    private fun checkAndWake() {
        val app = applicationContext
        val config = ConfigStore.load(app)
        if (!config.autoWakeEnabled) return
        val wakeMinute = if (config.autoWakeAggressive) 1 else config.autoWakeMinute
        // 下拉控制中心本身就是一次自启尝试，无论最终 fork 还是跳过都要留痕。
        if (!AutoWakeScheduler.isPastWakeTime(wakeMinute)) {
            WakeLog.addSkipped(app, "控制中心")
            return
        }
        if (AutoWakeScheduler.isRenewedToday(config)) {
            WakeLog.addSkipped(app, "控制中心")
            return
        }
        AutoWakeScheduler.fireWake(app, "控制中心")
    }
}
