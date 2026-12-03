// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.app.provider

import android.content.Context

/**
 * 控制中心 Tile 是否已加入快捷面板。
 *
 * 状态来源（不读 sysui_qs_tiles——vivo 对第三方 App 隐藏该 key；不用 root）：
 *  - [noteListening]：onStartListening 回调只在 Tile 位于面板上时发生 → 置 true。
 *    用户下拉控制中心、或 App 用 requestListeningState 主动请求时都会回调。
 *  - onTileRemoved → 置 false（用户移除磁贴的权威回调）。
 *
 * 不用超时判 false：系统可能缓存绑定状态不回调，超时判 false 会覆盖刚落盘的 true。
 * 校准窗口 [beginCalibration]/[endCalibration] 仅用于让 App 主动请求的回调不触发自启拉起。
 */
object TileStateStore {
    private const val PREFS = "tile_state"
    private const val KEY_ADDED = "added"

    @Volatile
    private var cachedAdded: Boolean? = null

    @Volatile
    private var calibrating = false

    fun isAdded(context: Context): Boolean {
        cachedAdded?.let { return it }
        return runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ADDED, false)
        }.getOrDefault(false)
    }

    fun setAdded(context: Context, added: Boolean) {
        cachedAdded = added
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ADDED, added).apply()
        }
    }

    /** onStartListening：Tile 在面板上才会回调，直接置 true。 */
    fun noteListening(context: Context) = setAdded(context, true)

    fun beginCalibration() { calibrating = true }
    fun endCalibration() { calibrating = false }
    fun isCalibrating(): Boolean = calibrating
}
