/*
 * 星火燎原 SparkFlame — 版权声明与贡献者告示
 *
 * 本文件为 v1.7.2 起新增/改写代码，采用 PolyForm Shield License 1.0.0：
 * 允许个人使用、修改与非竞争性再分发；禁止以换皮/套壳/"实用替代品"形式
 * 提供与许可方竞争的产品或服务，竞争性使用须事先取得作者书面授权。
 * 协议全文见 LICENSE-POLYFORM-SHIELD.md、NOTICE。
 */

// SPDX-License-Identifier: SFAL-1.0
// Copyright (c) 2026 WorldMargin. See LICENSE.SPARKFLAME.md and NOTICE.

package com.worldmargin.autospark.host.im

import android.content.Context
import com.worldmargin.autospark.core.ModLog
import com.worldmargin.autospark.core.HostRuntime
import org.json.JSONArray
import org.json.JSONObject
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.io.File

/**
 * IM 资料链路的混淆符号定位与缓存。
 *
 * 抖音每次发版可能改混淆名（单例字段 INSTANCE → LIZ 等），写死会失效。
 * 这里用 DexKit 按**结构特征**在 dex 里定位查询方法，取其类名/方法名/参数类名缓存到文件：
 *  - 同版本命中缓存：零扫描
 *  - 版本变化：缓存失效，首次打开时扫描一次并缓存
 *
 * [ensureReady] 在抖音首次打开、符号未就绪时调用，可传进度回调给宿主侧浮层；
 * 扫描完成后后续快照刷新直接命中缓存，不再有"边刷新边扫描"的竞态。
 *
 * 特征（版本间稳定）：查询方法名为 getUser、两参、第二参 Function1、返回 IMUser。
 * 字段级（uid / scene）仍用运行时反射按类型识别——拿到参数类名后遍历即可，不必写死字段名。
 */
object ObfsCache {
    private const val CACHE_FILE = "obfs_cache.json"
    private const val KEY_VERSION = "version"
    private const val KEY_REPO_CLASS = "repoClass"
    private const val KEY_FETCHER = "fetcher"
    private const val KEY_REQUEST_CLASS = "requestClass"
    private const val KEY_USER_CLASS = "userClass"

    private const val METHOD_NAME = "getUser"
    private const val FUNCTION1 = "kotlin.jvm.functions.Function1"
    private const val IM_USER_KEY = "IMUser"

    @Volatile
    private var dexkitLoaded = false

    data class Symbols(
        val repoClass: String,
        val fetcher: String,
        val requestClass: String,
        val userClass: String,
    )

    /**
     * 确保符号就绪（同步，供后台线程调用）。缓存命中直接返回 true；
     * 否则分阶段扫描并回调进度。返回是否就绪。
     */
    fun ensureReady(
        context: Context,
        onProgress: ((String) -> Unit)? = null,
    ): Boolean {
        val version = hostVersion(context)
        if (readCache(context, version) != null) return true
        // 已知版本直接用内置符号：play 版 dex 极多（51 个 / 400MB+），全量扫描会卡死，
        // 而这些版本类名已核实，不必扫。新版本仍走下面的 DexKit 扫描。
        if (KNOWN_SYMBOLS.containsKey(version)) {
            ModLog.i("命中已知符号表（$version），跳过 DexKit 扫描")
            return true
        }
        onProgress?.invoke("正在准备扫描环境…")
        if (!loadDexkit()) {
            ModLog.w("dexkit 不可用，跳过符号扫描")
            return false
        }
        onProgress?.invoke("正在解析抖音界面…")
        val apkPath = context.applicationInfo.sourceDir ?: return false
        onProgress?.invoke("正在定位会话符号…")
        val scanned =
            runCatching { scanDex(apkPath) }
                .onFailure { ModLog.w("IM 混淆符号扫描失败：${it.message}") }
                .getOrNull()
        if (scanned == null) {
            onProgress?.invoke("扫描未完成，稍后重试")
            return false
        }
        writeCache(context, version, scanned)
        onProgress?.invoke("扫描完成")
        return true
    }

    /**
     * 已知版本的符号兜底：DexKit 全量扫描在 play 版（51 个 dex / 400MB+）上极慢甚至卡死，
     * 而这些版本的 IM 类名与国内版一致，直接用已知值，不必每次等扫描。
     * 只在缓存未命中时用；新版本仍走 DexKit 扫描，避免混淆一变就失效。
     */
    private val KNOWN_SYMBOLS: Map<String, Symbols> =
        mapOf(
            // play 版 41.x：类名与国内版一致（已在 base.apk 的 dex 中核实存在）
            "41.1.0:410100" to
                Symbols(
                    repoClass = "com.ss.android.ugc.aweme.im.sdk.core.IMUserRepository",
                    fetcher = "getUser",
                    requestClass = "com.ss.android.ugc.aweme.im.sdk.core.UserRequestParam",
                    userClass = "com.ss.android.ugc.aweme.im.service.model.IMUser",
                ),
        )

    /** 只查缓存，不扫描。供运行时 resolve 使用（扫描已由 ensureReady 前置完成）。 */
    fun symbols(context: Context): Symbols? {
        val version = hostVersion(context)
        return readCache(context, version) ?: KNOWN_SYMBOLS[version]
    }

    /** 强制重扫：删缓存并重新走 ensureReady（供 UI 手动触发）。 */
    fun rescan(context: Context): Boolean {
        runCatching { cacheFile(context).delete() }
        return ensureReady(context)
    }

    /**
     * 状态 JSON（供宿主状态页展示）：版本码、解析来源、符号详情、是否可反射验证。
     * 只读，不触发扫描。
     */
    fun statusJson(context: Context): String {
        val version = hostVersion(context)
        val cached = readCache(context, version)
        val fromKnown = KNOWN_SYMBOLS[version]
        val source =
            when {
                cached != null -> "缓存"
                fromKnown != null -> "已知表"
                else -> "未就绪"
            }
        val sym = cached ?: fromKnown
        val obj = JSONObject()
        obj.put("version", version)
        obj.put("source", source)
        if (sym != null) {
            obj.put("repoClass", sym.repoClass)
            obj.put("fetcher", sym.fetcher)
            obj.put("requestClass", sym.requestClass)
            obj.put("userClass", sym.userClass)
        } else {
            obj.put("detail", "缓存未命中且不在已知表，需要 DexKit 扫描")
        }
        return obj.toString()
    }

    /**
     * 验证符号在当前宿主里是否真实可用（Class.forName + 方法特征），返回 JSON。
     * 只读校验，不改缓存。UI 用来区分「有符号但失效」和「正常」。
     */
    fun verifyJson(context: Context): String {
        val version = hostVersion(context)
        val sym = symbols(context)
        val obj = JSONObject()
        obj.put("version", version)
        if (sym == null) {
            obj.put("ok", false).put("items", JSONArray())
            return obj.toString()
        }
        val loader =
            runCatching { HostRuntime.requireClassLoader() }.getOrNull()
        if (loader == null) {
            obj.put("ok", false).put("items", JSONArray())
            return obj.toString()
        }
        // 逐条验证：每条符号单独给 ok，UI 直接列条目 + ✓/✗，不堆文字日志
        val repoOk =
            runCatching { Class.forName(sym.repoClass, false, loader); true }.getOrDefault(false)
        val userOk =
            runCatching { Class.forName(sym.userClass, false, loader); true }.getOrDefault(false)
        val reqOk =
            runCatching { Class.forName(sym.requestClass, false, loader); true }.getOrDefault(false)
        val fetchOk =
            if (repoOk) {
                runCatching {
                    val repo = Class.forName(sym.repoClass, false, loader)
                    repo.declaredMethods.any { m ->
                        m.name == sym.fetcher && m.parameterCount == 2 &&
                            m.parameterTypes[1].name == FUNCTION1 && m.returnType.name == sym.userClass
                    }
                }.getOrDefault(false)
            } else false
        val items =
            JSONArray().apply {
                put(item("仓库类", sym.repoClass, repoOk))
                put(item("用户类", sym.userClass, userOk))
                put(item("请求类", sym.requestClass, reqOk))
                put(item("查询方法", sym.fetcher, fetchOk))
            }
        obj.put("ok", repoOk && userOk && reqOk && fetchOk)
        obj.put("items", items)
        return obj.toString()
    }

    private fun item(
        name: String,
        value: String,
        ok: Boolean,
    ): JSONObject =
        JSONObject()
            .put("name", name)
            .put("value", value)
            .put("ok", ok)

    private fun hostVersion(context: Context): String =
        runCatching {
            val pi = context.packageManager.getPackageInfo(context.applicationInfo.packageName, 0)
            "${pi.versionName}:${pi.longVersionCode}"
        }.getOrDefault("unknown")

    private fun cacheFile(context: Context): File = File(context.filesDir, CACHE_FILE)

    private fun readCache(context: Context, version: String): Symbols? =
        runCatching {
            val file = cacheFile(context)
            if (!file.isFile) return@runCatching null
            val obj = JSONObject(file.readText())
            if (obj.optString(KEY_VERSION) != version) return@runCatching null
            val repo = obj.optString(KEY_REPO_CLASS)
            val fetcher = obj.optString(KEY_FETCHER)
            val request = obj.optString(KEY_REQUEST_CLASS)
            val user = obj.optString(KEY_USER_CLASS)
            if (repo.isBlank() || fetcher.isBlank() || request.isBlank() || user.isBlank()) {
                return@runCatching null
            }
            Symbols(repo, fetcher, request, user)
        }.getOrNull()

    private fun writeCache(context: Context, version: String, s: Symbols) {
        runCatching {
            JSONObject()
                .put(KEY_VERSION, version)
                .put(KEY_REPO_CLASS, s.repoClass)
                .put(KEY_FETCHER, s.fetcher)
                .put(KEY_REQUEST_CLASS, s.requestClass)
                .put(KEY_USER_CLASS, s.userClass)
                .let { cacheFile(context).writeText(it.toString()) }
            ModLog.i("IM 混淆符号已缓存（$version）")
        }.onFailure { ModLog.w("IM 混淆符号缓存失败：${it.message}") }
    }

    /**
     * 加载 dexkit（仅首次扫描时；缓存命中不会走到这里）。
     *
     * 关于复用：LSPosed 为每个模块分配独立的 classloader namespace，
     * 即使别的模块已加载 libdexkit.so，本模块 loadLibrary 仍会加载自己那份
     * （不同 namespace 无法共享 so 映射，强行 load 别人的路径会导致 JNI 注册错乱）。
     * 这是框架隔离限制，无法在模块侧绕过；好在 DexKit 只在版本变化时扫描一次，
     * 加载后 bridge 及时 close，常驻开销很小。
     */
    private fun loadDexkit(): Boolean {
        if (dexkitLoaded) return true
        dexkitLoaded =
            runCatching { System.loadLibrary("dexkit") }
                .onSuccess { ModLog.i("dexkit 已加载") }
                .onFailure { ModLog.w("dexkit 加载失败：${it.message}") }
                .isSuccess
        return dexkitLoaded
    }

    private fun scanDex(apkPath: String): Symbols? =
        DexKitBridge.create(apkPath)?.use { bridge ->
            // 只按方法名 + 参数个数定位；请求参数类型是被混淆的 UserRequestParam（不是 String），
            // 不能写死到 paramTypes。取回结果后再按第二参 Function1 / 返回 IMUser 过滤。
            val results =
                bridge.findMethod(
                    FindMethod().matcher(
                        MethodMatcher().apply {
                            name = METHOD_NAME
                            paramCount = 2
                        },
                    ),
                )
            val m =
                results.firstOrNull { cand ->
                    val params = cand.paramTypeNames.orEmpty()
                    val secondOk = params.size >= 2 && params[1] == FUNCTION1
                    val returnOk = (cand.returnTypeName ?: "").contains(IM_USER_KEY)
                    secondOk && returnOk
                } ?: return@use null
            val request = m.paramTypeNames?.firstOrNull() ?: return@use null
            Symbols(
                repoClass = m.declaredClassName ?: m.className ?: return@use null,
                fetcher = m.name ?: return@use null,
                requestClass = request,
                userClass = m.returnTypeName ?: return@use null,
            )
        }
}
