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

import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject

/**
 * JS 库导入验证：在隔离沙盒里试编译 + 试执行，提取导出方法名。
 *
 * 约定：库源码是一个**表达式**，求值为导出对象，通常写成 IIFE：
 * ```
 * (function(){
 *   var table = [...];            // 闭包内，不泄漏
 *   return { today: function(){ ... } };
 * })()
 * ```
 *
 * 验证 scope 里**不放 ctx**——库若试图读 ctx.* 会 ReferenceError，当场拒绝。
 * 这样保证库是纯函数、不捕获会话上下文，跨会话复用导出对象才安全。
 */
object JsLibImporter {
    data class Result(
        val exports: List<String>,
        val error: String? = null,
    )

    /** 名字必须是合法 JS 标识符，且不能撞保留的命名空间。 */
    fun validName(name: String): Boolean =
        name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*")) &&
            name !in setOf("ctx", "builtin", "io", "template", "macro", "system", "functions", "result")

    fun validate(source: String): Result {
        if (source.isBlank()) return Result(emptyList(), "源码为空")
        // 库必须纯函数：静态拒绝任何 ctx 引用（函数体里运行时才访问的执行时抓不到）
        if (Regex("""\bctx\s*\.""").containsMatchIn(source)) {
            return Result(emptyList(), "库不能访问 ctx（要的数据请通过函数参数传入）")
        }
        val cx = Context.enter()
        try {
            cx.optimizationLevel = -1
            cx.languageVersion = Context.VERSION_ES6
            cx.setClassShutter(SparkScriptEngine.denyJava)
            val scope = cx.initStandardObjects()
            // 探针 scope 里没有 ctx：库访问 ctx 会 ReferenceError，被下面 catch 拒绝
            val value =
                cx.evaluateString(scope, "($source)", "jslib-probe", 1, null)
                    ?: return Result(emptyList(), "库没有返回导出对象")
            if (value === org.mozilla.javascript.Undefined.instance || value === Scriptable.NOT_FOUND) {
                return Result(emptyList(), "库没有返回导出对象（要 return 一个对象）")
            }
            val obj = value as? ScriptableObject
                ?: return Result(emptyList(), "库返回的不是对象（类型：${Context.toString(value)}）")
            val exports =
                obj.getIds()
                    .mapNotNull { it as? String }
                    .filter { it.isNotBlank() }
                    .sorted()
            return Result(exports, if (exports.isEmpty()) "库导出对象为空" else null)
        } catch (t: Throwable) {
            return Result(emptyList(), "库执行失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            Context.exit()
        }
    }
}
