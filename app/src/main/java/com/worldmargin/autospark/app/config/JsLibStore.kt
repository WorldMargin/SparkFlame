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

package com.worldmargin.autospark.app.config

import android.content.Context
import java.io.File

/**
 * JS 库源码存储：每库一个 .js 文件，不进 spark_config.json。
 *
 * 库体量可能是模板/宏总和的几十倍，塞进配置会让每次 ConfigStore.load() 都解析一遍，
 * 还跟着分档双写 / 导出迁移走，太重。配置里只留 [JsLibMeta]，源码在这里按 id 读写。
 *
 * 全局共享（不分 profile）：库是纯工具代码，与账号 / 抖音版本无关。
 */
object JsLibStore {
    private const val DIR = "libs"

    private fun dir(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    fun file(
        context: Context,
        id: String,
    ): File = File(dir(context), "$id.js")

    fun read(
        context: Context,
        id: String,
    ): String? =
        runCatching { file(context, id).readText(Charsets.UTF_8) }.getOrNull()

    fun write(
        context: Context,
        id: String,
        source: String,
    ) {
        val target = file(context, id)
        val temp = File(target.parentFile, "$id.tmp")
        temp.writeText(source, Charsets.UTF_8)
        if (!temp.renameTo(target)) {
            target.writeText(source, Charsets.UTF_8)
            temp.delete()
        }
    }

    fun delete(
        context: Context,
        id: String,
    ) {
        file(context, id).delete()
    }

    /** 内置只读库：随 App 发布在 assets/libs/，用户一键导入，不必自己找源码。 */
    data class Builtin(
        val id: String,
        val name: String,
        val asset: String,
        val exports: List<String>,
        val description: String,
    )

    /**
     * lunar-javascript（MIT）：农历/节气/生肖/干支/节日。
     * 导出签名固定（从库源码提取），内置库跳过试执行验证——426KB 库在 2 秒指令预算里会超时。
     */
    val BUILTINS =
        listOf(
            Builtin(
                id = "builtin_lunar",
                name = "lunar",
                asset = "libs/lunar.js",
                exports =
                    listOf(
                        "Solar", "Lunar", "LunarMonth", "LunarYear", "LunarTime", "LunarUtil",
                        "SolarUtil", "HolidayUtil", "EightChar", "Foto", "FotoUtil", "Tao",
                        "TaoUtil", "NineStar", "NineStarUtil", "ShouXingUtil", "I18n",
                        "SolarWeek", "SolarMonth", "SolarSeason", "SolarHalfYear", "SolarYear",
                    ),
                description = "农历/节气/生肖/干支/节日（MIT，6tail）",
            ),
        )

    /**
     * 内置库附带的预置函数：返回一个闭包对象，把 lunar 库的复杂 API 封成简单方法。
     * 随 lunar 库导入自动出现在「宏/函数 → 函数」页，可编辑/删除；函数名与方法名均用英文。
     */
    fun sampleFunctionsFor(builtin: Builtin): List<UserFunction> =
        if (builtin.id != "builtin_lunar") emptyList() else
            listOf(
                UserFunction(
                    id = "lunar_tool",
                    name = "lunarTool",
                    params = "",
                    body = """
                        function lunarTool() {
                          var lib = ctx.libs.lunar;
                          if (!lib) return null;
                          var names = ["小寒","大寒","立春","雨水","惊蛰","春分","清明","谷雨","立夏","小满","芒种","夏至","小暑","大暑","立秋","处暑","白露","秋分","寒露","霜降","立冬","小雪","大雪","冬至"];
                          function ymd(d){ return d.getFullYear() + "-" + ("0" + (d.getMonth() + 1)).slice(-2) + "-" + ("0" + d.getDate()).slice(-2); }
                          return {
                            // 某年某节气的公历日期，如 jieqi(2027,"惊蛰") -> "2027-03-06"
                            jieqi: function(year, name){
                              var i = names.indexOf(String(name).trim());
                              if (i < 0) return "";
                              var days = lib.LunarYear.fromYear(parseInt(year)).getJieQiJulianDays();
                              return lib.Solar.fromJulianDay(days[2 + i]).toYmd();
                            },
                            // 某天的农历信息：{ date, lunar, jieqi, festivals, shengxiao }
                            day: function(date){
                              var d = date ? new Date(date) : new Date();
                              var l = lib.Solar.fromDate(d).getLunar();
                              return { date: ymd(d), lunar: l.getMonthInChinese() + "月" + l.getDayInChinese(), jieqi: l.getJieQi() || "", festivals: l.getFestivals(), shengxiao: l.getYearShengXiao() };
                            },
                            // 从某天起（默认今天）90 天内最近的农历节日 -> { name, date }，没有返回 null
                            nextFestival: function(date){
                              var base = date ? new Date(date) : new Date();
                              for (var i = 0; i < 90; i++){
                                var d = new Date(base.getTime()); d.setDate(d.getDate() + i);
                                var fs = lib.Solar.fromDate(d).getLunar().getFestivals();
                                if (fs && fs.length) return { name: fs[0], date: ymd(d) };
                              }
                              return null;
                            }
                          };
                        }
                    """.trimIndent(),
                    desc = "农历工具闭包：jieqi(年,节气)/day(日期?)/nextFestival(日期?)",
                ),
            )

    /** 从 assets 导入内置库：写源码文件，返回元数据（调用方写进配置）。 */
    fun importBuiltin(
        context: Context,
        builtin: Builtin,
    ): JsLibMeta? {
        val source =
            runCatching { context.assets.open(builtin.asset).bufferedReader(Charsets.UTF_8).use { it.readText() } }
                .getOrNull() ?: return null
        write(context, builtin.id, source)
        return JsLibMeta(
            id = builtin.id,
            name = builtin.name,
            exports = builtin.exports,
            size = source.toByteArray(Charsets.UTF_8).size,
            enabled = true,
            importedAt = System.currentTimeMillis(),
        )
    }

    /** 清掉配置里已不存在的孤儿文件（元数据删了但文件没删干净时兜底）。 */
    fun prune(
        context: Context,
        aliveIds: Set<String>,
    ) {
        dir(context).listFiles()?.forEach { file ->
            val id = file.name.substringBeforeLast('.')
            if (file.extension == "js" && id !in aliveIds) file.delete()
        }
    }
}
