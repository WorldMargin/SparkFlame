package com.worldmargin.autospark.app.config

import android.content.Context
import android.os.Process
import com.worldmargin.autospark.app.provider.ConfigOps

/**
 * 来源分档：同一份 APK 被国内版 / Google Play 版宿主注入时，配置与附属资源各存一份。
 *
 * 分档只由调用方 uid 决定（包名不可伪造），与模块 App 界面当前选中的档无关；
 * 界面选中的 [current] 只决定「管理界面自己读写哪一份」。
 */
object HostProfile {
    /** 国内版、fallback、未知来源；沿用历史文件名，保证老数据不丢。 */
    const val DEFAULT = "default"

    /** Google Play 版。 */
    const val PLAY = "play"

    /**
     * 公共档：存两版相同的资源（贴纸目录、表情包等与账号无关的二进制资源）。
     * 只用于资源目录，不参与配置读写路由；配置仍按 default / play 各自独立。
     */
    const val PUBLIC = "public"

    private const val PREFS = "host_profile"
    private const val KEY_CURRENT = "current"

    private const val PKG_DOMESTIC = "com.ss.android.ugc.aweme"
    private const val PKG_PLAY = "com.ss.android.ugc.aweme.mobile"

    /** 从 callerUid 反查包名，映射到 profile key。 */
    fun fromCallerUid(context: Context, uid: Int): String {
        // 广播拿不到发送方 uid 时不能猜；本进程 uid 是模块 App 自己，统一走界面选中的档
        if (uid == ConfigOps.CALLER_UID_UNKNOWN || uid == Process.myUid()) return DEFAULT
        val packages = runCatching { context.packageManager.getPackagesForUid(uid) }.getOrNull()
        return fromPackages(packages)
    }

    /** 宿主进程内按自身包名判断来源（宿主进程里 context.packageName 就是宿主包名）。 */
    fun fromPackage(packageName: String?): String = if (packageName == PKG_PLAY) PLAY else DEFAULT

    /** 是否是我们支持的宿主包名（国内版 / play 版）。 */
    fun isHostPackage(packageName: String?): Boolean =
        packageName == PKG_DOMESTIC || packageName == PKG_PLAY

    private fun fromPackages(packages: Array<out String?>?): String =
        if (packages?.any { it == PKG_PLAY } == true) PLAY else DEFAULT

    /** 当前 UI 选中的 profile（持久化，默认 [DEFAULT]）。 */
    fun current(context: Context): String {
        val saved =
            runCatching {
                context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_CURRENT, DEFAULT)
            }.getOrDefault(DEFAULT)
        // profile 会拼进文件名，必须做白名单校验，拒绝任意字符串
        return saved?.takeIf { it in all() } ?: DEFAULT
    }

    /** 切换管理界面查看 / 编辑的档；不影响 IPC 的来源路由。 */
    fun select(context: Context, profile: String) {
        val safe = profile.takeIf { it in all() } ?: DEFAULT
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CURRENT, safe)
                .apply()
        }
    }

    fun all(): List<String> = listOf(DEFAULT, PLAY)

    fun label(profile: String): String = if (profile == PLAY) "Google Play 版" else "国内版"

    /** 下一个档（设置页点击切换用）。 */
    fun next(profile: String): String = if (profile == PLAY) DEFAULT else PLAY
}
