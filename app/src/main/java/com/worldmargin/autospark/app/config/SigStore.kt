package com.worldmargin.autospark.app.config

import android.content.Context

/**
 * 共享状态存储（模块进程私有 SharedPreferences）：授权位 + 新手引导进度。
 *
 * 这些是「全局状态」，跟国内版 / play 版无关，两版共用同一份，不按 profile 分档：
 *  - 签名不符时的「无视风险」授权位
 *  - 新手引导进度（搜索 / 分享 / 隐藏 / 发出去一次）
 *
 * 放 SharedPreferences 而不是配置文件，是为了**不随「导出配置」被带到别的设备 / 别的改包上**。
 * 授权位尤其不能被迁移绕过。
 *
 * 写入方：签名提示弹窗、设置页引导；读取方：模块 App 自己 + ConfigProvider（供宿主跨进程读授权位）。
 */
object SigStore {
    private const val PREFS = "spark_guard"
    private const val KEY_ACCEPTED = "signature_accepted"
    private const val KEY_GUIDE_SEARCHED = "guide_searched"
    private const val KEY_GUIDE_SHARED = "guide_shared"
    private const val KEY_GUIDE_DISMISSED = "guide_dismissed"
    private const val KEY_GUIDE_SENT = "guide_sent"

    fun accepted(context: Context): Boolean =
        runCatching { prefs(context).getBoolean(KEY_ACCEPTED, false) }.getOrDefault(false)

    fun accept(context: Context) {
        // 一次性决定，用 commit 落盘：宿主马上会跨进程来读，apply 的异步写可能读到旧值。
        runCatching { prefs(context).edit().putBoolean(KEY_ACCEPTED, true).commit() }
    }

    fun guideSearched(context: Context): Boolean = prefs(context).getBoolean(KEY_GUIDE_SEARCHED, false)

    fun guideShared(context: Context): Boolean = prefs(context).getBoolean(KEY_GUIDE_SHARED, false)

    fun guideDismissed(context: Context): Boolean = prefs(context).getBoolean(KEY_GUIDE_DISMISSED, false)

    /** 任一版本成功发过一次就算完成。 */
    fun guideSent(context: Context): Boolean = prefs(context).getBoolean(KEY_GUIDE_SENT, false)

    fun markGuideSearched(context: Context) = put(KEY_GUIDE_SEARCHED, true, context)

    fun markGuideShared(context: Context) = put(KEY_GUIDE_SHARED, true, context)

    fun setGuideDismissed(context: Context, value: Boolean) = put(KEY_GUIDE_DISMISSED, value, context)

    fun markGuideSent(context: Context) = put(KEY_GUIDE_SENT, true, context)

    private fun put(
        key: String,
        value: Boolean,
        context: Context,
    ) {
        runCatching { prefs(context).edit().putBoolean(key, value).apply() }
    }

    /** 从旧 SparkConfig / 旧 spark_guide.xml 迁移一次（老用户升级后进度不丢）。 */
    fun migrateGuideFrom(
        config: SparkConfig,
        context: Context,
    ) {
        val p = prefs(context)
        // 旧版 GuideState 单独存的 spark_guide：先并进来
        val old =
            runCatching { context.applicationContext.getSharedPreferences("spark_guide", Context.MODE_PRIVATE) }.getOrNull()
        if (config.guideSearched || old?.getBoolean("searched", false) == true) markGuideSearched(context)
        if (config.guideShared || old?.getBoolean("shared", false) == true) markGuideShared(context)
        if (config.guideDismissed || old?.getBoolean("dismissed", false) == true) setGuideDismissed(context, true)
        if (config.sentDays.isNotEmpty() || old?.getBoolean("sent", false) == true) markGuideSent(context)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
