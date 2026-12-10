/*
 * 星火燎原 SparkFlame — 版权声明与贡献者告示
 *
 * 本文件为 v1.9.2 起新增/改写代码，采用 PolyForm Shield License 1.0.0：
 * 允许个人使用、修改与非竞争性再分发；禁止以换皮/套壳/"实用替代品"形式
 * 提供与许可方竞争的产品或服务，竞争性使用须事先取得作者书面授权。
 * 协议全文见 LICENSE-POLYFORM-SHIELD.md、NOTICE。
 */

// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.worldmargin.autospark.BuildConfig

/**
 * 进程间调用的统一鉴权（uid 反查包名 + 共享口令，双重）。
 *
 * 背景：模块 App 与宿主（抖音）不同签名，无法用 signature 级 permission 双向互认；
 * 两个接收器又必须 exported。防护分两层：
 *  1) 宿主侧 receiver（收模块指令）注册时要求模块 App 定义的 signature 权限
 *     （见 AndroidManifest 的 *.permission.IPC），系统投递前拦截无权限的第三方 App；
 *  2) 各 receiver 再校验 uid 反查包名 + 编译期口令 [BuildConfig.IPC_TOKEN] 作纵深。
 *
 * 注意：API 34+ 广播的 getSentFromUid() 常返回 -1（拿不到发送方 uid），此时
 * 凭 token 放行（token 只在本 APK 双方间共享，第三方拿不到）。真正限制外部调用的是第 1 层系统权限。
 * 反向（抖音→模块）不能用 signature 权限——抖音没有我方签名，会全被拒，只能用 token + 包名。
 */
object CallGuard {
    const val KEY_TOKEN = "spark_ipc_token"
    const val UID_UNKNOWN = -1

    /** 给跨进程意图盖上口令（发送端调用）。 */
    fun stamp(intent: Intent): Intent = intent.putExtra(KEY_TOKEN, BuildConfig.IPC_TOKEN)

    /** 从 extras 里取出口令并带上包信息（供 ConfigOps 走广播路径时透传）。 */
    fun stamp(extras: Bundle?): Bundle =
        (extras ?: Bundle()).apply { putString(KEY_TOKEN, BuildConfig.IPC_TOKEN) }

    /** 口令比对（常量时间风格，避免时序侧信道）。 */
    fun tokenMatches(intent: Intent?): Boolean {
        val got = intent?.getStringExtra(KEY_TOKEN) ?: return false
        val want = BuildConfig.IPC_TOKEN
        if (got.length != want.length) return false
        var diff = 0
        for (i in got.indices) diff = diff or (got[i].code xor want[i].code)
        return diff == 0
    }

    fun tokenMatches(extras: Bundle?): Boolean {
        val got = extras?.getString(KEY_TOKEN) ?: return false
        val want = BuildConfig.IPC_TOKEN
        if (got.length != want.length) return false
        var diff = 0
        for (i in got.indices) diff = diff or (got[i].code xor want[i].code)
        return diff == 0
    }

    /**
     * 从广播接收器上下文里取发送方 uid。API 34+ 用 getSentFromUid；
     * API 29~33 用 getSendingUid()（compileSdk 已移除 stub，只能反射）；更早一律未知。
     */
    fun senderUid(receiver: BroadcastReceiver): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return runCatching { receiver.getSentFromUid() }.getOrDefault(UID_UNKNOWN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching {
                receiver.javaClass.getMethod("getSendingUid").invoke(receiver) as Int
            }.getOrDefault(UID_UNKNOWN)
        }
        return UID_UNKNOWN
    }

    /**
     * 校验一次跨进程调用：口令正确 + 发送方 uid 对应的包名在允许集合内（或与本进程同 uid）。
     *
     * @param uid 发送方 uid（getSentFromUid / Binder.getCallingUid / 自测时 Process.myUid()）
     * @param allowPackages 允许的包名集合
     */
    fun allowed(
        context: Context,
        uid: Int,
        allowPackages: Collection<String>,
        intent: Intent? = null,
        extras: Bundle? = null,
        /**
         * 动态注册的 receiver 上 getSentFromUid() 在部分 ROM / 高版本返回 -1，
         * 此时若 token 正确仍放行——token 是编译期常量、只有本 APK 双方知道，
         * 足以挡住第三方随手广播。静态 receiver 保持严格（拿不到 uid 就拒绝）。
         */
        allowUidUnknownWithToken: Boolean = false,
    ): Boolean {
        val tokenOk = if (intent != null) tokenMatches(intent) else tokenMatches(extras)
        if (!tokenOk) return false
        if (uid == UID_UNKNOWN) return allowUidUnknownWithToken
        if (uid == android.os.Process.myUid()) return true
        val packages = runCatching { context.packageManager.getPackagesForUid(uid) }.getOrNull()
            ?: return false
        return packages.any { it in allowPackages }
    }
}
