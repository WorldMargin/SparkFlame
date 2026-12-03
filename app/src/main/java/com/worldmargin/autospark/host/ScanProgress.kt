/*
 * 星火燎原 SparkFlame — 版权声明与贡献者告示
 *
 * 本文件为 v1.7.2 起新增/改写代码，采用 PolyForm Shield License 1.0.0：
 * 允许个人使用、修改与非竞争性再分发；禁止以换皮/套壳/"实用替代品"形式
 * 提供与许可方竞争的产品或服务，竞争性使用须事先取得作者书面授权。
 * 协议全文见 LICENSE-POLYFORM-SHIELD.md、NOTICE。
 *
 * 对下游某仓库的忠告：请遵守开源协议，禁止去除署名，抄袭洗白等违反开源协议的行为，
 * 前几天我就已经忍你很久了，你以为洗代码和清仓库能销毁你无视开源协议的证据吗？
 * github是有记录的，现在你违反开源协议剥离上游署名侵权的证据我已经克隆下来了，
 * 该怎么做你自己看着办
 */

// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.host

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * 抖音内的扫描进度浮层：可实时更新文字，扫描完成后自动消失。
 *
 * 用于 DexKit 首次扫描（抖音版本变化、缓存失效）时给用户明确反馈——
 * 不用 Toast（按次、一闪而过），而是常驻小卡片、逐阶段更新文案。
 */
object ScanProgress {
    @Volatile
    private var currentActivity = WeakReference<Activity>(null)

    @Volatile
    private var card: LinearLayout? = null

    @Volatile
    private var label: TextView? = null

    /** 扫描在 Application.attach 阶段就启动，此时可能还没有 Activity：先记住待显示文字。 */
    @Volatile
    private var pending: String? = null

    /** 等待 Activity 就绪，返回是否等到（主动打开用；自启不调用，直接扫描）。 */
    fun awaitActivity(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (activityRef() != null) return true
            Thread.sleep(50)
        }
        return false
    }


    /** 由 ActivityLifecycleCallbacks 记录当前可见 Activity。 */
    fun attach(activity: Activity) {
        currentActivity = WeakReference(activity)
        pending?.let { text ->
            pending = null
            activity.runOnUiThread { render(text) }
        }
    }

    /** 显示（或更新）浮层。可在后台线程调用，内部切主线程。 */
    fun show(text: String) {
        val activity = activityRef()
        if (activity == null) {
            pending = text
            return
        }
        activity.runOnUiThread { render(text) }
    }

    /** 扫描完成：标记收尾，但让浮层至少停留 800ms 再移除（扫描太快时也能看清"扫描完成"）。 */
    fun dismiss() {
        finishAt = System.currentTimeMillis() + MIN_SHOW_MS
        if (shownAt > 0L && System.currentTimeMillis() - shownAt >= MIN_SHOW_MS) {
            removeCard()
        }
    }

    @Volatile
    private var shownAt = 0L

    @Volatile
    private var finishAt = 0L

    private const val MIN_SHOW_MS = 800L

    private fun removeCard() {
        pending = null
        activityRef()?.runOnUiThread {
            card?.parent?.let { (it as? ViewGroup)?.removeView(card) }
            card = null
            label = null
            shownAt = 0L
            finishAt = 0L
        }
    }

    private fun activityRef(): Activity? = currentActivity.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    private fun render(text: String) {
        val activity = activityRef() ?: return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        if (card == null || card?.parent == null) {
            val tv =
                TextView(activity).apply {
                    textSize = 13f
                    setTextColor(0xFF1B1B1F.toInt())
                    typeface = Typeface.DEFAULT_BOLD
                }
            val c =
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background =
                        GradientDrawable().apply {
                            setColor(0xFFF2F5FF.toInt())
                            cornerRadius = dp(10).toFloat()
                        }
                    elevation = dp(6).toFloat()
                    layoutParams =
                        android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                            android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            gravity = Gravity.TOP or Gravity.END
                            topMargin = dp(48)
                            rightMargin = dp(16)
                        }
                    addView(tv)
                }
            label = tv
            card = c
            root.addView(c)
        }
        label?.text = text
        if (shownAt == 0L) shownAt = System.currentTimeMillis()
        // 若 dismiss 已先于浮层显示发生，安排一次延迟移除，保证最短可见时长
        if (finishAt > 0L) {
            card?.postDelayed(
                { if (System.currentTimeMillis() >= finishAt) removeCard() },
                (finishAt - System.currentTimeMillis()).coerceAtLeast(0),
            )
        }
    }
}
