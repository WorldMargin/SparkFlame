package com.worldmargin.autospark.app.provider

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ResultReceiver

/**
 * 配置 RPC 的广播入口：抖音进程发显式广播过来，这里复用 [ConfigOps.call]，
 * 再用 intent 里带的 [ResultReceiver] 把结果通过 binder token 回传。
 *
 * 相比 ContentProvider，显式广播不受 package visibility 限制——play 版抖音没有
 * QUERY_ALL_PACKAGES 也能找到模块 App；回执同样不走包查询，所以两边都通。
 */
class ConfigRpcReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // receiver 取不到就没法回执；仍完整跑一遍分发，避免异常往外抛
        val receiver =
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(ConfigContract.KEY_RECEIVER, ResultReceiver::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(ConfigContract.KEY_RECEIVER) as? ResultReceiver
                }
            }.getOrNull()

        // 广播是在本进程里直接分发的，Binder.getCallingUid() 只会拿到自己的 uid，
        // 授权查询必须改用发送方 uid；拿不到就传哨兵值，让查询直接拒绝。
        val callerUid = senderUid()

        val result =
            runCatching {
                val method = intent.getStringExtra(ConfigContract.KEY_METHOD)
                if (method.isNullOrEmpty()) {
                    Bundle().apply { putBoolean(ConfigContract.KEY_OK, false) }
                } else {
                    ConfigOps.call(
                        context.applicationContext,
                        method,
                        intent.getStringExtra(ConfigContract.KEY_ARG),
                        intent.getBundleExtra(ConfigContract.KEY_EXTRAS),
                        callerUid,
                        intent.getStringExtra(ConfigContract.KEY_SOURCE_PACKAGE),
                    )
                }
            }.getOrElse { Bundle().apply { putBoolean(ConfigContract.KEY_OK, false) } }

        // 必须回执：调用方在 CountDownLatch 上等，漏发就是 3 秒超时
        runCatching { receiver?.send(0, result) }
    }

    /**
     * 广播发送方 uid：API 34+ 用 [getSentFromUid]；API 29~33 用 getSendingUid()
     * （compileSdk 37 的 stub 已移除这个方法，只能反射调）；API < 29 没有 sending uid，
     * 直接返回哨兵值，让授权查询拒绝，不把本进程 uid 当成调用方。
     */
    private fun senderUid(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return runCatching { getSentFromUid() }.getOrDefault(ConfigOps.CALLER_UID_UNKNOWN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching {
                javaClass.getMethod("getSendingUid").invoke(this) as Int
            }.getOrDefault(ConfigOps.CALLER_UID_UNKNOWN)
        }
        return ConfigOps.CALLER_UID_UNKNOWN
    }
}
