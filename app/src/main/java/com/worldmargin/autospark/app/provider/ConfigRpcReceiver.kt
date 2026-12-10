package com.worldmargin.autospark.app.provider

import android.content.BroadcastReceiver
import android.os.Build
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import com.worldmargin.autospark.core.AuthGate
import com.worldmargin.autospark.core.CallGuard
import com.worldmargin.autospark.core.ModLog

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
        // 调用方鉴权必须用发送方 uid；拿不到就传哨兵值，鉴权会一律拒绝。
        val callerUid = CallGuard.senderUid(this)

        // 统一鉴权：uid 反查包名（模块 App / 两个宿主版本）+ 口令，双重。
        // 挡住任意第三方 App 发 RPC 读写配置、注入会话、触发标记等。
        val allow =
            listOf(AuthGate.MODULE_PACKAGE) +
                listOf("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.mobile")
        if (!CallGuard.allowed(context, callerUid, allow, intent = intent, allowUidUnknownWithToken = true)) {
            ModLog.w("配置 RPC 拒绝：调用方未通过鉴权（uid=$callerUid）")
            runCatching { receiver?.send(0, Bundle().apply { putBoolean(ConfigContract.KEY_OK, false) }) }
            return
        }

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

}
