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

/**
 * 从脚本源码里静态提取 `ctx.libs.<名字>` 引用，用于：
 * - 保存模板/宏时记录 libRefs（精确依赖，不靠运行时猜测）
 * - 引擎启动时预热被引用的库
 * - SparkTransfer 导出/导入时带上库依赖
 *
 * 只能抓字面量 `ctx.libs.name`；动态访问 `ctx.libs[variable]` 抓不到——
 * 那种情况退化成首次访问时懒加载，不影响正确性，只是没预热。
 */
object LibRefs {
    private val LITERAL = Regex("""\bctx\s*\.\s*libs\s*\.\s*([A-Za-z_$][A-Za-z0-9_$]*)""")

    fun extract(vararg sources: String?): Set<String> =
        sources
            .filterNotNull()
            .flatMap { LITERAL.findAll(it).map { match -> match.groupValues[1] } }
            .toSet()
}
