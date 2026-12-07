/*
 * 星火燎原 SparkFlame — 版权声明与贡献者告示
 *
 * 本文件为 v1.9.x 起新增/改写代码，采用 PolyForm Shield License 1.0.0：
 * 允许个人使用、修改与非竞争性再分发；禁止以换皮/套壳/"实用替代品"形式
 * 提供与许可方竞争的产品或服务，竞争性使用须事先取得作者书面授权。
 * 协议全文见 LICENSE-POLYFORM-SHIELD.md、NOTICE。
 */

// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.app.script

import android.content.Context
import com.worldmargin.autospark.app.config.JsLibMeta
import com.worldmargin.autospark.app.config.JsLibStore
import com.worldmargin.autospark.core.ModLog
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject

/**
 * 把用户 JS 库挂到 `ctx.libs.<name>`，懒加载 + 编译缓存 + 会话级隔离。
 *
 * - 懒挂载：setGetterOrSetter 装 getter，脚本第一次访问 `ctx.libs.lunar` 才加载
 * - 编译缓存：源码编译成 Script 按 source 缓存（parse 是大头，只做一次）
 * - 会话隔离：每次渲染用缓存 Script 重新 exec 到当前 scope，生成全新导出对象，
 *   库内闭包状态不跨会话串；会话内对导出对象的修改只影响本会话
 *
 * 库源码是 IIFE 表达式，执行时包成 `(<source>)` 求值，结果对象即导出对象。
 */
object JsLibBridge {
    const val LIBS_OBJ = "libs"

    /**
     * 给 ctx 装 libs 对象。
     *
     * 实测 note：Rhino 1.7.15 里 setGetterOrSetter 配合 defineProperty 的 getter 在本场景不触发
     * （脚本读到 undefined），改用**按脚本引用静态挂载**：只 exec 脚本里 `ctx.libs.xxx` 明确引用到的库，
     * 其余不挂。这仍是懒加载（按引用加载，不是全量加载），且行为确定。
     * 动态访问 `ctx.libs[name]` 扫不到字面量：检测到 `ctx.libs[` 模式时挂全部库兜底。
     */
    fun install(
        androidContext: Context,
        cx: RhinoContext,
        ctxObject: Scriptable,
        libs: List<JsLibMeta>,
        script: String,
    ) {
        val libsObject = cx.newObject(ctxObject)
        ScriptableObject.putProperty(ctxObject, LIBS_OBJ, libsObject)
        val enabled = libs.filter { it.enabled && it.name.isNotBlank() }
        if (enabled.isEmpty()) return
        val referenced = LibRefs.extract(script)
        val dynamic = Regex("""\bctx\s*\.\s*libs\s*\[""").containsMatchIn(script)
        for (meta in enabled) {
            if (!dynamic && meta.name !in referenced) continue
            val value = load(androidContext, meta, libsObject, cx, ctxObject)
            if (value !== Scriptable.NOT_FOUND) {
                ScriptableObject.putProperty(libsObject, meta.name, value)
            }
        }
    }

    private fun load(
        androidContext: Context,
        meta: JsLibMeta,
        libsObject: Scriptable,
        cx: RhinoContext,
        scope: Scriptable,
    ): Any? {
        val source = JsLibStore.read(androidContext, meta.id)
        if (source.isNullOrBlank()) {
            ModLog.w("JS 库源码丢失：${meta.name}(${meta.id})")
            return Scriptable.NOT_FOUND
        }
        return try {
            val script = SparkScriptEngine.compileLib(cx, source)
            script.exec(cx, scope) as? Scriptable ?: Scriptable.NOT_FOUND
        } catch (t: Throwable) {
            ModLog.w("JS 库加载失败：${meta.name} - ${t.message ?: t.javaClass.simpleName}")
            Scriptable.NOT_FOUND
        }
    }

}
