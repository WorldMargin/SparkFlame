/*
 * 星火燎原 SparkFlame — 版权声明与贡献者告示
 *
 * 本文件为 v1.7.2 起新增/改写代码，采用 PolyForm Shield License 1.0.0：
 * 允许个人使用、修改与非竞争性再分发；禁止以换皮/套壳/"实用替代品"形式
 * 提供与许可方竞争的产品或服务，竞争性使用须事先取得作者书面授权。
 * 协议全文见 LICENSE-POLYFORM-SHIELD.md、NOTICE。
 */

package com.worldmargin.autospark.host.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.widget.Toast
import com.worldmargin.autospark.core.HostRuntime
import com.worldmargin.autospark.core.ModLog
import com.worldmargin.autospark.core.AuthGate
import com.worldmargin.autospark.host.account.AccountBridge
import com.worldmargin.autospark.app.config.BuiltinTemplates
import com.worldmargin.autospark.app.config.ConversationSnapshot
import com.worldmargin.autospark.app.config.SparkConfig
import com.worldmargin.autospark.app.config.ConfigClient
import com.worldmargin.autospark.app.provider.ConfigContract
import com.worldmargin.autospark.app.script.EmptyResultException
import com.worldmargin.autospark.app.script.SparkScriptEngine
import com.worldmargin.autospark.host.im.ImBridge
import com.worldmargin.autospark.host.im.ImMsgBridge
import com.worldmargin.autospark.host.im.StickerCatalog
import com.worldmargin.autospark.host.im.StickerCache
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.javascript.Function
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import com.worldmargin.autospark.app.config.SandboxVar
import com.worldmargin.autospark.app.script.TemplateVarPrelude
import com.worldmargin.autospark.core.DouToastHelper

/**
 * 自动续火花（运行在抖音进程内）。
 *
 * 流程：读配置 → 扫描会话 → 取「需要续」的 → 用模板脚本渲染文案 → 发送 → 记录当日已发。
 * 文案来源：该会话的模板内容；无则用默认模板；再无则用 [DEFAULT_SCRIPT]。
 */
object AutoSparkBridge {
    private const val DEFAULT_LIMIT = 200

    /** 打开抖音后稍等 IM 初始化；之后就靠探测（refreshSnapshot 成功即视为就绪）。 */
    private const val START_DELAY_MS = 5_000L

    /** 探测间隔：取不到会话就等这么久再试，近似握手重试。 */
    private const val RETRY_DELAY_MS = 2_500L

    /** 最多探测这么多次（约 5s + 22×2.5s ≈ 60s 封顶）。 */
    private const val MAX_ATTEMPTS = 22

    /** 唤醒模块进程后等它就绪的时间。 */
    private const val WAKE_WAIT_MS = 2_000L

    /** 再等一次：冷启动可能只是慢，避免把「正在起」误判成「起不来」。 */
    private const val WAKE_RETRY_MS = 1_500L

    /** 模块 App 的 applicationId（广播 / Activity 跳转用；构建期注入）。 */
    private val MODULE_PACKAGE: String get() = AuthGate.MODULE_PACKAGE

    /** 空页面的全限定类名：代码包名与 applicationId 不同，不能拼。 */
   
    private val refreshReceiverInstalled = AtomicBoolean(false)

    @Volatile
    private var refreshReceiver: BroadcastReceiver? = null

    /**
     * 无任何模板时的兜底文案（模板页的「按时问候」内置模板用的就是这份）。
     * 注意：它**不会**自动生效——没写文案的会话一律不发。
     */
    val DEFAULT_SCRIPT: String get() = BuiltinTemplates.GREETING.body

    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    /**
     * 某会话要执行的完整程序：**自定义函数注入 → 模板脚本 → 宏（按顺序）**。
     *
     * 「空白模板」不是不发：会话自己写的文案就是这里的 body。
     * 只有**文案与宏都没有**时返回空串，[runRenew] 才跳过这个会话（不回退默认模板）。
     */
    fun scriptFor(
        config: SparkConfig,
        conversationId: String,
    ): String {
        val body = config.conversation(conversationId)?.body?.trim().orEmpty()
        val macros = config.macrosFor(listOf(conversationId) + listOfNotNull(config.conversation(conversationId)?.inheritFrom))
        if (body.isEmpty() && macros.isEmpty()) return ""
        return config.composeProgram(body, macros)
    }

    /** 脚本可见的沙盒环境：归属、已有数据、会话列表。 */
    private fun sandboxEnv(
        config: SparkConfig,
        conversationId: String,
        conversations: org.json.JSONArray,
        only: Set<String> = emptySet(),
        ignoreSentToday: Boolean = false,
    ): SparkScriptEngine.SandboxEnv =
        SparkScriptEngine.SandboxEnv(
            data = config.sandbox.groupBy { it.owner },
            conversations = conversationsJson(config, conversations, only, ignoreSentToday),
            mountTargets = mountTargetsJson(config, conversationId),
            templateInfo = templateInfoJson(config, conversationId),
            macroNames = macroNamesJson(config),
            info = infoJson(config, conversations, only, ignoreSentToday),
            emojis = emojiCatalogJson(),
            stickers = stickerCatalogJson(),
            maxCommits = config.maxCommits,
            stickerPushMode = config.stickerPushMode,
            preview = false,
            // 全挂 getter（装 getter 零开销，库本身懒加载）；不按引用过滤——
            // 动态访问 ctx.libs[name] 抓不到字面量，过滤掉会彻底失效。
            libs = config.libs,
        )

    /**
     * 把互动贴纸目录（名字 + 图片地址）推给模块，供脚本 `sticker()` / 面板查找。
     *
     * 只推 [usable] 里的（见 StickerCache）：官方下架的活动贴纸地址会 404，
     * 这些既缓存不到图、发出去也是坏消息，直接从目录里去掉。
     *
     * 什么时候调用由 [ResourceSync] 决定；这里只负责推，返回是否成功。
     */
    internal fun syncStickerCatalog(
        context: Context,
        usable: Set<String>,
    ): Boolean =
        runCatching {
            val items =
                StickerCatalog.items(context).filter { item ->
                    usable.isEmpty() || com.worldmargin.autospark.core.StickerKey.md5(item.staticUrl) in usable
                }
            if (items.isEmpty()) return@runCatching false
            val arr = org.json.JSONArray()
            items.forEach { item ->
                arr.put(
                    org.json.JSONObject()
                        .put("name", item.name)
                        .put("static", item.staticUrl)
                        .put("animate", item.animateUrl),
                )
            }
            val moduleVersion = com.worldmargin.autospark.BuildConfig.VERSION_NAME
            val douyinVersion =
                runCatching {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
                }.getOrDefault("")
            ConfigClient.putStickers(context, arr.toString(), moduleVersion, douyinVersion)
        }.getOrDefault(false)

    /** 贴纸目录 JSON（`[{name,static,animate}]`），供脚本 sticker()/ctx.sticker 查询。 */
    private fun stickerCatalogJson(): String =
        runCatching {
            val context = HostRuntime.context!!
            val usable = StickerCache.usableKeys(context)
            val arr = org.json.JSONArray()
            StickerCatalog.items(context)
                .filter { usable.isEmpty() || com.worldmargin.autospark.core.StickerKey.md5(it.staticUrl) in usable }
                .forEach { item ->
                    arr.put(org.json.JSONObject().put("name", item.name).put("static", item.staticUrl).put("animate", item.animateUrl))
                }
            arr.toString()
        }.getOrDefault("[]")

    /** 按名字生成互动表情 content（目录来自 keva 的 interactive_resource_config）。 */
    private fun stickerContentFor(
        context: Context,
        name: String,
    ): String {
        if (name.isBlank()) return ""
        val usable = StickerCache.usableKeys(context)
        val item =
            com.worldmargin.autospark.host.im.StickerCatalog.items(context).firstOrNull { item ->
                item.name == name &&
                    (usable.isEmpty() || com.worldmargin.autospark.core.StickerKey.md5(item.staticUrl) in usable)
            } ?: return ""
        val url =
            org.json.JSONObject()
                .put("uri", item.staticUrl)
                .put("url_list", org.json.JSONArray().put(item.staticUrl))
                .put("width", 100)
                .put("height", 100)
                .put("data_size", 0)
        val content =
            org.json.JSONObject()
                .put("danmaku_id", "")
                .put("danmaku_text", "")
                .put("display_name", item.name)
                .put("emoji_from", "lite")
                .put("id", item.name)
                .put("emoji_source", "system_provided")
                .put("emoji_type", "lite_emoji")
                .put("height", 100)
                .put("width", 100)
                .put("image_id", 0)
                .put("image_type", "png")
                .put("match_uid", "")
                .put("message_reply_display_type", 0)
                .put("package_id", 0)
                .put("replace_nick_user_id", "")
                .put("show_notice", false)
                .put("source_schema", "")
                .put("resource_type", 4)
                .put("sticker_type", 12)
                .put("top_desc_receiver_v3", "")
                .put("top_desc_scene_type", 0)
                .put("top_desc_sender_v3", "")
                .put("top_desc_uid_match", "")
                .put("updateConversationTime", true)
                .put("url", url)
                .put("version", "2")
                .put("createdAt", 0)
                .put("is_card", false)
                .put("msgHint", "")
                .put("aweType", 507)
        return content.toString()
    }

    /** 表情目录 JSON（`[{code,name,pinyin}]`），进程内缓存一次。 */
    @Volatile
    private var emojiCatalogCache: String? = null

    private fun emojiCatalogJson(): String {
        emojiCatalogCache?.let { return it }
        val context = HostRuntime.context ?: return "[]"
        val built =
            runCatching {
                val root = java.io.File(context.dataDir, "small_emoji_res")
                val emojiDir =
                    root.listFiles()
                        ?.mapNotNull { java.io.File(it, "emoji_android").takeIf { d -> d.isDirectory } }
                        ?.firstOrNull() ?: return@runCatching "[]"
                val info = java.io.File(emojiDir, "info.json")
                if (!info.isFile) return@runCatching "[]"
                val stickers = org.json.JSONObject(info.readText()).optJSONArray("stickers") ?: return@runCatching "[]"
                val staticDir = java.io.File(emojiDir, "static")
                val array = org.json.JSONArray()
                for (i in 0 until stickers.length()) {
                    val item = stickers.optJSONObject(i) ?: continue
                    if (item.optInt("hide", 0) == 1) continue
                    val uri = item.optString("uri")
                    if (uri.isBlank() || !java.io.File(staticDir, uri).isFile) continue
                    var name = item.optString("show_name").trim()
                    val display = item.optString("display_name").trim()
                    if (name.isEmpty() && display.startsWith("[") && display.endsWith("]")) {
                        name = display.substring(1, display.length - 1)
                    }
                    if (name.isEmpty()) continue
                    val code = if (display.startsWith("[") && display.endsWith("]")) display else "[$name]"
                    array.put(
                        org.json.JSONObject()
                            .put("code", code)
                            .put("name", name)
                            .put("pinyin", uri.substringBeforeLast(".")),
                    )
                }
                array.toString()
            }.getOrDefault("[]")
        emojiCatalogCache = built
        return built
    }

    /** 宏 id → 名字（`ctx.macro.name` 用）。 */
    private fun macroNamesJson(config: SparkConfig): String {
        val names = JSONObject()
        config.macros.forEach { macro -> names.put(macro.id, macro.name) }
        return names.toString()
    }

    /** 一个会话在本轮里的三种发送口径（供脚本筛选）。 */
    private class SendFlags(
        /** 自动一轮会不会发它（按抖音判定 / 手动归属，且今天还没发）。 */
        val auto: Boolean,
        /** 手动一轮会不会发它（点名时只看点名，否则按候选；手动不受「今日已发」限制）。 */
        val manual: Boolean,
        /** 本轮实际会不会发（当前是哪种轮次就按哪种口径）。 */
        val will: Boolean,
    )

    /**
     * 算出会话的三种发送口径。
     *
     * [only] 非空 = 手动点名发送；[ignoreSentToday] = 这一轮不看「今日已发」（手动发送就是）。
     * 自动轮的口径和 [runRenew] 的候选筛选保持一致：群聊只有手动移进「已选目标」才发、
     * 强制移出的不发、其余看抖音的 needsRenewal。
     */
    private fun sendFlags(
        config: SparkConfig,
        id: String,
        isGroup: Boolean,
        spark: JSONObject?,
        sentToday: Boolean,
        only: Set<String>,
        ignoreSentToday: Boolean,
    ): SendFlags {
        val forced = id in config.forcedRenew
        val candidate =
            when {
                id in config.forcedSkip -> false
                isGroup -> forced
                else -> forced || (spark?.optBoolean("hasSpark") == true && spark.optBoolean("needsRenewal"))
            }
        val auto = candidate && !sentToday
        val manual = if (only.isNotEmpty()) id in only else candidate
        val manualRound = only.isNotEmpty() || ignoreSentToday
        val will = if (manualRound) manual && (ignoreSentToday || !sentToday) else auto
        return SendFlags(auto, manual, will)
    }

    /** `ctx.system.getAllConversation()` 的返回值（字段少而稳定，不把原始负载带进脚本）。 */
    private fun conversationsJson(
        config: SparkConfig,
        conversations: org.json.JSONArray,
        only: Set<String> = emptySet(),
        ignoreSentToday: Boolean = false,
    ): String {
        val array = org.json.JSONArray()
        val today = dayFormat.format(Date())
        val selectedIds = config.selectedIds()
        for (index in 0 until conversations.length()) {
            val item = conversations.optJSONObject(index) ?: continue
            val spark = item.optJSONObject("spark")
            val id = item.optString("conversationId")
            val isGroup = item.optBoolean("isGroup")
            val selected = id in selectedIds
            val sentToday = config.sentDays[id] == today
            val flags = sendFlags(config, id, isGroup, spark, sentToday, only, ignoreSentToday)
            array.put(
                JSONObject()
                    .put("id", id)
                    .put("nickname", item.optString("name"))
                    .put("name", displayName(item))
                    .put("remark", item.optString("remarkName"))
                    .put("peerUid", item.optString("peerUid"))
                    .put("tags", tagsJson(config, id))
                    .put("days", spark?.optInt("days") ?: 0)
                    .put("state", spark?.optInt("state", -1) ?: -1)
                    .put("stateText", spark?.optString("stateText") ?: "")
                    .put("isGroup", isGroup)
                    .put("selected", selected)
                    .put("sentToday", sentToday)
                    .put("manualSend", flags.manual)
                    .put("autoSend", flags.auto)
                    .put("willSend", flags.will),
            )
        }
        return array.toString()
    }

    /** 这个会话要跑的宏名下的挂载目标（按宏名去重）。 */
    private fun mountTargetsJson(
        config: SparkConfig,
        conversationId: String,
    ): String {
        val targets = mutableSetOf<String>()
        val template = config.conversation(conversationId)
        config.macrosFor(listOf(conversationId) + listOfNotNull(template?.inheritFrom)).forEach { macro ->
            targets += macro.appliesTo
            targets += macro.templateOnly
        }
        return org.json.JSONArray(targets.toList()).toString()
    }

    /** 按 id 取信息的三张表：会话 / 模板 / 宏。 */
    private fun infoJson(
        config: SparkConfig,
        conversations: org.json.JSONArray,
        only: Set<String> = emptySet(),
        ignoreSentToday: Boolean = false,
    ): String {
        val convs = JSONObject()
        val today = dayFormat.format(Date())
        val selectedIds = config.selectedIds()
        for (index in 0 until conversations.length()) {
            val item = conversations.optJSONObject(index) ?: continue
            val id = item.optString("conversationId")
            if (id.isEmpty()) continue
            val spark = item.optJSONObject("spark")
            val isGroup = item.optBoolean("isGroup")
            val sentToday = config.sentDays[id] == today
            val flags = sendFlags(config, id, isGroup, spark, sentToday, only, ignoreSentToday)
            val own = config.conversation(id)
            val parentId = own?.inheritFrom.orEmpty()
            val parentGroup = config.group(parentId)
            val parentBody =
                when {
                    parentGroup != null -> parentGroup.body
                    parentId == SparkConfig.BUILTIN_BLANK -> ""
                    else -> BuiltinTemplates.byId(parentId.removePrefix("builtin:"))?.body.orEmpty()
                }
            val macroList = org.json.JSONArray()
            config.macrosFor(listOf(id) + listOfNotNull(parentId.takeIf { it.isNotEmpty() })).forEach { macro ->
                macroList.put(JSONObject().put("id", macro.id).put("name", macro.name))
            }
            convs.put(
                id,
                JSONObject()
                    .put("id", id)
                    .put("nickname", item.optString("name"))
                    .put("name", displayName(item))
                    .put("remark", item.optString("remarkName"))
                    .put("peerUid", item.optString("peerUid"))
                    .put("tags", tagsJson(config, id))
                    .put("days", spark?.optInt("days") ?: 0)
                    .put("state", spark?.optInt("state", -1) ?: -1)
                    .put("stateText", spark?.optString("stateText") ?: "")
                    .put("isGroup", item.optBoolean("isGroup"))
                    .put("selected", id in selectedIds)
                    .put("sentToday", sentToday)
                    .put("manualSend", flags.manual)
                    .put("autoSend", flags.auto)
                    .put("willSend", flags.will)
                    .put("template", JSONObject().put("id", id).put("name", config.conversationLabel(id)).put("body", own?.body.orEmpty()))
                    .put(
                        "parent",
                        JSONObject()
                            .put("id", parentId)
                            .put("name", templateNameOf(config, id))
                            .put("body", parentBody),
                    )
                    .put("macros", macroList),
            )
        }
        val templates = JSONObject()
        config.groups.forEach { group ->
            val childs = org.json.JSONArray()
            config.conversations.filter { it.inheritFrom == group.id }.forEach { child ->
                childs.put(JSONObject().put("id", child.conversationId).put("name", config.conversationLabel(child.conversationId)))
            }
            templates.put(
                group.id,
                JSONObject()
                    .put("id", group.id)
                    .put("name", group.name)
                    .put("body", group.body)
                    .put("childs", childs)
                    .put("isBuiltin", false),
            )
        }
        val macros = JSONObject()
        config.macros.forEach { macro ->
            val templ = org.json.JSONArray()
            val conv = org.json.JSONArray()
            (macro.appliesTo + macro.templateOnly).forEach { target ->
                if (target.contains(":")) conv.put(target) else templ.put(target)
            }
            macros.put(
                macro.id,
                JSONObject()
                    .put("id", macro.id)
                    .put("name", macro.name)
                    .put("body", macro.body)
                    .put("templates", templ)
                    .put("conversations", conv),
            )
        }
        return JSONObject()
            .put("conversations", convs)
            .put("templates", templates)
            .put("macros", macros)
            .toString()
    }

    /** 模板信息：当前模板 id、父模板 id、父模板的派生列表。 */
    private fun templateInfoJson(
        config: SparkConfig,
        conversationId: String,
    ): String {
        val template = config.conversation(conversationId)
        val parentId = template?.inheritFrom.orEmpty()
        val childs = org.json.JSONArray()
        config.conversations.filter { it.inheritFrom == parentId }.forEach { child ->
            childs.put(JSONObject().put("id", child.conversationId).put("name", config.conversationLabel(child.conversationId)))
        }
        val parent =
            JSONObject()
                .put("id", parentId)
                .put("name", templateNameOf(config, conversationId))
                .put("childs", childs)
        val current =
            JSONObject()
                .put("id", conversationId)
                .put("name", config.conversationLabel(conversationId))
        return JSONObject()
            .put("template", current)
            .put("parent", parent)
            .toString()
    }

    /** `ctx.template.template`：当前生效的模板名（空白模板就是「空白模板」）。 */
    private fun templateNameOf(
        config: SparkConfig,
        conversationId: String,
    ): String {
        val parent = config.conversation(conversationId)?.inheritFrom?.let { config.templateName(it) }
        return parent ?: BuiltinTemplates.BLANK.name
    }

    /** `ctx.template.parent_template`：父模板名（两层结构下一般为空）。 */
    private fun parentTemplateNameOf(
        config: SparkConfig,
        conversationId: String,
    ): String = config.conversation(conversationId)?.inheritFrom?.let { config.templateName(it) }?.let { "" } ?: ""

    /** 把脚本改动写回配置（沙盒变量 + 宏挂载）。 */
    private fun applyScriptMutations(
        context: Context,
        config: SparkConfig,
        writes: List<com.worldmargin.autospark.app.config.SandboxVar>,
        deletes: List<Pair<String, String>>,
        macroOps: List<SparkScriptEngine.MacroOp>,
    ) {
        if (writes.isEmpty() && deletes.isEmpty() && macroOps.isEmpty()) return
        // 重新读一次：这一轮里 markSent 已经改过配置，
        // 拿跑步时的快照写回会把「今日已发」覆盖掉
        val latest = ConfigClient.read(context) ?: config
        val sandbox = latest.sandbox.toMutableList()
        writes.forEach { write ->
            val index = sandbox.indexOfFirst { it.owner == write.owner && it.key == write.key }
            if (index >= 0) sandbox[index] = write else sandbox += write
        }
        deletes.forEach { (owner, key) -> sandbox.removeAll { it.owner == owner && it.key == key } }
        var macros = latest.macros
        macroOps.forEach { op ->
            val targets = if (op.kind == "unmountAll") macros.indices.toList() else listOfNotNull(macros.indexOfFirst { it.id == op.name }.takeIf { it >= 0 })
            targets.forEach { index ->
                val macro = macros[index]
                val applies = macro.appliesTo.toMutableSet()
                val only = macro.templateOnly.toMutableSet()
                // 目标是模板时：传播 → appliesTo，仅模板 → templateOnly；两边互斥
                val isTemplate = op.targetId.isNotBlank() && !op.targetId.contains(":")
                when (op.kind) {
                    "mount" -> if (isTemplate && !op.inherit) {
                        applies -= op.targetId
                        only += op.targetId
                    } else {
                        only -= op.targetId
                        applies += op.targetId
                    }
                    else -> {
                        applies -= op.targetId
                        only -= op.targetId
                    }
                }
                macros = macros.toMutableList().also { it[index] = macro.copy(appliesTo = applies, templateOnly = only) }
            }
        }
        if (macroOps.isNotEmpty()) {
            ModLog.i("宏挂载变更：" + macroOps.joinToString { it.kind + "/" + it.name.take(8) + "/" + it.targetId.take(12) })
        }
        val updated = latest.copy(sandbox = sandbox, macros = macros)
        if (!ConfigClient.write(context, updated)) {
            ModLog.w("脚本沙盒 / 宏挂载写入失败")
        }
    }

    /**
     * 触发脚本注册的会话结果回调，并把回调里改的沙盒 / 宏挂载并进这一轮统一落盘。
     *
     * @param result [SparkScriptEngine.SEND_SUCCEED] / [SparkScriptEngine.SEND_SKIPPED] / [SparkScriptEngine.SEND_FAILED]
     * @param reason 具体原因（成功时为空串）
     */
    private fun fireResultCallbacks(
        callbacks: List<Function>,
        conversationId: String,
        result: String,
        reason: String,
        pendingSandbox: MutableList<SandboxVar>,
        pendingSandboxDeletes: MutableList<Pair<String, String>>,
        macroOps: MutableList<SparkScriptEngine.MacroOp>,
        segmentsJson: String = "",
    ) {
        if (callbacks.isEmpty()) return
        val extra =
            runCatching { SparkScriptEngine.notifySendResult(callbacks, conversationId, result, reason, segmentsJson) }
                .getOrNull() ?: return
        pendingSandbox.addAll(extra.sandboxWrites)
        pendingSandboxDeletes.addAll(extra.sandboxDeletes.map { it.owner to it.key })
        macroOps += extra.macroOps.map { op -> if (op.targetId.isBlank()) op.copy(targetId = conversationId) else op }
    }

    /**
     * 把当前会话列表写入快照（供管理界面展示）。
     *
     * 空扫描结果不写：冷启动时 IM 还没加载完会先给空列表，此时写入没有意义，
     * 也让调用方的重试（[pushSnapshotToModule]、[scheduleOnAppStart]）继续等。
     * 非空结果由 App 侧 [SparkConfig.mergeSnapshots] 合并进已有快照
     * （IM 是分批吐会话的，一次扫描不能代表完整列表）。
     */
    fun refreshSnapshot(context: Context): RefreshOutcome {
        // 兜底闸门：正常路径在 ModuleMain 就拦下了，这里再挡一次（防止别的入口绕过）
        if (!AuthGate.allowed(context)) return RefreshOutcome(false, "签名校验未通过（模块可能被改包）")
        val fetched = fetchConversations()
        val conversations = fetched.conversations ?: return RefreshOutcome(false, fetched.error)
        if (conversations.length() == 0) return RefreshOutcome(false, "IM 会话列表为空（还没加载完）")
        val now = System.currentTimeMillis()
        val snapshots = mutableListOf<ConversationSnapshot>()
        for (index in 0 until conversations.length()) {
            val conversation = conversations.optJSONObject(index) ?: continue
            val spark = conversation.optJSONObject("spark")
            snapshots +=
                ConversationSnapshot(
                    conversationId = conversation.optString("conversationId"),
                    name = conversation.optString("name"),
                    remark = conversation.optString("remarkName"),
                    avatar = conversation.optString("peerAvatar"),
                    peerUid = conversation.optString("peerUid"),
                    days = spark?.optInt("days") ?: 0,
                    state = spark?.optInt("state", -1) ?: -1,
                    stateText = spark?.optString("stateText") ?: "",
                    recoverDays = spark?.optInt("recoverDays") ?: 0,
                    recoverNeedDays = spark?.optInt("recoverNeedDays") ?: 0,
                    hasSpark = spark?.optBoolean("hasSpark") == true,
                    needsRenewal = spark?.optBoolean("needsRenewal") == true,
                    isGroup = conversation.optBoolean("isGroup"),
                    updatedAt = now,
                )
        }
        traceConversations(context, fetched)
        val written = ConfigClient.putSnapshots(context, snapshots)
        if (!written) return RefreshOutcome(false, "快照写入配置失败（跨进程通道不可用）")
        // 头像：宿主拉取后推给模块缓存（模块无联网权限）。失败不影响快照刷新。
        runCatching {
            // uid 用 peerUid，群聊没有独立用户头像时用 conversationId 兜底
            val items = snapshots.map { (it.peerUid.ifBlank { it.conversationId }) to it.avatar }
            val pushed = com.worldmargin.autospark.host.im.AvatarCache.sync(context, items)
            if (pushed > 0) ModLog.i("补推头像 $pushed 张")
        }.onFailure { ModLog.w("头像同步失败：${it.message}") }
        // 快照落盘后按保留策略清理：不在已选目标里的会话，模板与发送记录按 30 天宽限期清掉
        ConfigClient.prune(context, now)
        return RefreshOutcome(true, "${snapshots.size} 个会话")
    }

    /** 临时：把最近 20 条 msgType=5 消息原文写到 files/spark_sticker_dump.json，供逆向贴纸结构。 */
    private fun dumpSticker(
        context: Context,
        conversationId: String,
    ) {
        val result =
            runCatching {
                com.worldmargin.autospark.host.im.ImMsgBridge.getMessagesJson(
                    conversationId,
                    null,
                    30,
                    listOf(5),
                )
            }.getOrElse { "{\"ok\":false,\"error\":\"$it\"}" }
        runCatching {
            java.io.File(context.filesDir, "spark_sticker_dump.json").writeText(result)
        }
    }

    /**
     * 注册「刷新会话」与「立即发送」广播接收器（跑在抖音进程内）。
     *
     * 管理界面在模块进程发 [ConfigContract.ACTION_REFRESH_SNAPSHOT]，宿主收到后重新扫描会话，
     * 成功再回发 [ConfigContract.ACTION_SNAPSHOT_UPDATED] 通知界面刷新；
     * 发 [ConfigContract.ACTION_SEND_NOW] 则立即手动发送一轮，结果通过
     * [ConfigContract.ACTION_SEND_DONE] 回给界面。
     */
    fun installRefreshReceiver(context: Context) {
        if (!refreshReceiverInstalled.compareAndSet(false, true)) return
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    received: Context?,
                    intent: Intent?,
                ) {
                    val action = intent?.action
                    // 调用方鉴权（uid 反查包名 + 口令）：宿主侧这些 receiver 全部 exported，
                    // 不加校验则任意 App 都能调这些接口。只放行模块 App。
                    val uid = com.worldmargin.autospark.core.CallGuard.senderUid(this)
                    if (!com.worldmargin.autospark.core.CallGuard.allowed(
                            context, uid, listOf(AuthGate.MODULE_PACKAGE), intent = intent,
                            allowUidUnknownWithToken = true,  // 动态 receiver 拿不到 sending uid
                        )
                    ) {
                        ModLog.w("宿主指令广播拒绝：$action 调用方未通过鉴权（uid=$uid）")
                        return
                    }
                    ConfigClient.touchHost(context, System.currentTimeMillis())
                    when (action) {
                        ConfigContract.ACTION_PING_HOST -> {
                            // 探活：立刻回执（界面拿到回执才认为宿主在线）
                            runCatching { context.sendBroadcast(com.worldmargin.autospark.core.CallGuard.stamp(Intent(ConfigContract.ACTION_HOST_ALIVE))) }
                                .onFailure { ModLog.e("探活回执发送失败", it) }
                        }

                        ConfigContract.ACTION_AUTO_WAKE_FIRE -> {
                            // 定时自启标记（带时间戳）：超 3 分钟视为残留，丢弃且不自杀。
                            val firedAt = intent.getLongExtra("at", 0L)
                            val age = System.currentTimeMillis() - firedAt
                            val expired = firedAt <= 0L || age > 3 * 60 * 1000L
                            autoWakeTriggered.set(!expired)
                            val line = "自启标记：${if (expired) "过期(age=$age ms)，丢弃" else "有效(age=$age ms)"}"
                            ModLog.i(line)
                            runCatching { java.io.File(context.filesDir, "autostart_trace.log").appendText("${System.currentTimeMillis()} $line\n") }
                        }

                        ConfigContract.ACTION_SEND_NOW -> {
                            val targets = intent.getStringArrayListExtra(ConfigContract.EXTRA_TARGETS).orEmpty()
                            Thread({ sendNowAndNotify(context, targets) }, "spark-send").apply { isDaemon = true }.start()
                        }

                        ConfigContract.ACTION_SYMBOL_OP -> {
                            val op = intent.getStringExtra("op") ?: "check"
                            Thread(
                                {
                                    val result =
                                        runCatching {
                                            val oc = com.worldmargin.autospark.host.im.ObfsCache
                                            // 先验证：通过就跳过重解析；不通过才重新解析再验证
                                            var verify = JSONObject(oc.verifyJson(context))
                                            var rescanned = false
                                            if (op == "rescan" || (op == "check" && !verify.optBoolean("ok"))) {
                                                oc.rescan(context)
                                                rescanned = true
                                                verify = JSONObject(oc.verifyJson(context))
                                            }
                                            JSONObject()
                                                .put("op", op)
                                                .put("rescanned", rescanned)
                                                .put("verify", verify)
                                                .put("status", JSONObject(oc.statusJson(context)))
                                                .toString()
                                        }.getOrElse { JSONObject().put("op", op).put("error", it.message ?: "异常").toString() }
                                    runCatching {
                                        context.sendBroadcast(
                                            com.worldmargin.autospark.core.CallGuard.stamp(
                                                Intent(ConfigContract.ACTION_SYMBOL_RESULT).putExtra("json", result),
                                            ),
                                        )
                                    }.onFailure { ModLog.e("符号结果回执发送失败", it) }
                                },
                                "spark-symbol",
                            ).apply { isDaemon = true }.start()
                        }

                        ConfigContract.ACTION_RES_SYNC -> {
                            // App 刚起来，顺手把资源补一遍：它此刻在处理请求，回推一定有着落。
                            // 它那边一张图都没有（重装 / 清数据）时强制补一轮，否则按刷新时机走。
                            Thread(
                                {
                                    val missing = ConfigClient.stickerAssets(context).version == null
                                    ResourceSync.maybeSync(context, force = missing)
                                },
                                "spark-res",
                            ).apply { isDaemon = true }.start()
                        }

                        "com.worldmargin.autospark.action.TEST_STICKER" -> {
                            val cid = intent.getStringExtra("conversation_id").orEmpty()
                            Thread(
                                {
                                    val name = intent.getStringExtra("name").orEmpty()
                                    val content =
                                        stickerContentFor(context, name).ifBlank {
                                            com.worldmargin.autospark.host.im.ImMsgBridge.XUHUOHUA_STICKER_CONTENT
                                        }
                                    val result =
                                        runCatching {
                                            com.worldmargin.autospark.host.im.ImMsgBridge.sendStickerJson(cid, content)
                                        }.getOrElse { "{\"ok\":false,\"error\":\"$it\"}" }
                                    runCatching {
                                        java.io.File(context.filesDir, "spark_sticker_send.json").writeText(result)
                                    }
                                },
                                "spark-sticker",
                            ).start()
                        }

                        "com.worldmargin.autospark.action.DUMP_STICKER" -> {
                            val cid = intent.getStringExtra("conversation_id").orEmpty()
                            Thread({ dumpSticker(context, cid) }, "spark-dump").apply { isDaemon = true }.start()
                        }

                        else -> Thread({ refreshAndNotify(context) }, "spark-refresh").apply { isDaemon = true }.start()
                    }
                }
            }
        refreshReceiver = receiver
        val filter =
            IntentFilter().apply {
                addAction(ConfigContract.ACTION_REFRESH_SNAPSHOT)
                addAction(ConfigContract.ACTION_SEND_NOW)
                addAction(ConfigContract.ACTION_PING_HOST)
                addAction(ConfigContract.ACTION_RES_SYNC)
                addAction(ConfigContract.ACTION_SYMBOL_OP)
                addAction(ConfigContract.ACTION_AUTO_WAKE_FIRE)
                addAction("com.worldmargin.autospark.action.DUMP_STICKER")
                addAction("com.worldmargin.autospark.action.TEST_STICKER")
            }
        runCatching {
            // 要求发送方持有模块 App 的 signature 权限：只有同签名的模块 App 发的广播能投递进来，
            // 第三方 App 的 SEND_NOW / REFRESH 等在系统投递前就被丢弃（连 onReceive 都进不去）。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(
                    receiver, filter, ConfigContract.IPC_PERMISSION, null, Context.RECEIVER_EXPORTED,
                )
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter, ConfigContract.IPC_PERMISSION, null)
            }
        }.onFailure { ModLog.e("刷新会话广播注册失败", it) }
    }

    /**
     * 手动发送一轮（界面点「立即发送」，或抖音设置页入口选「立即续火花」）。
     *
     * 不受总开关与「今日已发」限制：这是用户明确点的操作；[targets] 为空表示发给所有「已选目标」。
     * [toast] 为 true 时直接在宿主里弹提示（抖音设置页入口那条路径用，管理界面不在前台）。
     */
    private fun sendNowAndNotify(
        context: Context,
        targets: List<String>,
        toast: Boolean = false,
    ) {
        wakeModule(context)
        val summary = runRenew(context, respectEnabled = false, only = targets.toSet(), ignoreSentToday = true)
        // 发完把快照写回模块 App：不用打开 App 也能看到最新状态与已发记录
        pushSnapshotToModule(context, attempts = 2)
        val line =
            if (summary.optBoolean("ok")) {
                val sent = summary.optJSONArray("sent")
                val skipped = summary.optJSONArray("skipped")
                val failed = summary.optJSONArray("failed")
                "手动发送：已发 ${sent?.length() ?: 0} / 跳过 ${skipped?.length() ?: 0} / 失败 ${failed?.length() ?: 0}" +
                    detailOf(sent, "已发") + detailOf(skipped, "跳过") + detailOf(failed, "失败")
            } else {
                "手动发送未执行：${summary.optString("error")}"
            }
        HostTrace.add(context, HostTrace.CAT_RUN, line)
        ModLog.i(line)
        if (toast) {
            val brief = line.lineSequence().first()
            runCatching { Toast.makeText(context, brief, Toast.LENGTH_LONG).show() }
        }
        runCatching {
            context.sendBroadcast(
                com.worldmargin.autospark.core.CallGuard.stamp(Intent(ConfigContract.ACTION_SEND_DONE).putExtra(ConfigContract.EXTRA_SUMMARY, line)),
            )
        }.onFailure { ModLog.e("发送结果广播失败", it) }
    }

    /** 抖音设置页入口里的「立即续火花」：就地发一轮，结果用提示告诉用户。 */
    fun manualSendInPlace(context: Context) {
        Thread({ sendNowAndNotify(context, emptyList(), toast = true) }, "spark-send-now")
            .apply { isDaemon = true }
            .start()
    }

    /** 把结果数组拼成「名字（原因）」的短串，便于界面直接展示。 */
    private fun detailOf(
        items: JSONArray?,
        label: String,
    ): String {
        if (items == null || items.length() == 0) return ""
        val names =
            (0 until items.length()).mapNotNull { index ->
                val item = items.optJSONObject(index) ?: return@mapNotNull null
                val name = item.optString("name").ifBlank { item.optString("conversationId").takeLast(6) }
                val reason = item.optString("reason").ifBlank { item.optString("error") }
                if (reason.isBlank()) name else "$name（$reason）"
            }
        return if (names.isEmpty()) "" else "\n$label：" + names.joinToString("、")
    }

    /**
     * 叫醒模块进程（让它的 ContentProvider 安装上）。
     *
     * 先发 `ACTION_WAKE` 定向广播（带 `FLAG_INCLUDE_STOPPED_PACKAGES`，覆盖安装后的「停用」状态也能收到），
     * 再等它把 provider 装好。等不到通常只有两种情况：
     * ① 模块 App 被系统置为「停用」（`adb install` 覆盖安装、`am force-stop` 之后）；
     * ② 机型不允许跨应用启动 —— vivo / iQOO 的「关联启动」关掉时，
     *    provider 调用会被拒（日志同样是 `Failed to find provider info`）。
     *
     * 本模块**不需要**「自启动」：平时不在后台跑，只在宿主调 provider 时被动拉起。
     */
    private fun wakeModule(context: Context) {
        ConfigClient.touchHost(context, System.currentTimeMillis())
        runCatching {
            context.sendBroadcast(
                Intent(ConfigContract.ACTION_WAKE)
                    .setPackage(MODULE_PACKAGE)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
            )
        }.onFailure { ModLog.e("唤醒模块进程失败", it) }
        Thread.sleep(WAKE_WAIT_MS)
        if (ConfigClient.read(context) != null) return
        // 冷启动可能只是慢，再给一次机会，避免误报
        Thread.sleep(WAKE_RETRY_MS)
        if (ConfigClient.read(context) != null) return
        // 两种可能：被停用；或机型禁止跨应用启动（「关联启动」关着），进程建不起来。
        // 后者日志里同样是 "Failed to find provider info for …config"
        if (!isModuleStopped(context)) {
            ModLog.w("模块配置不可读：模块 App 进程未运行，且未被允许拉起")
            hintModuleUnreachableOncePerDay(context)
            return
        }
        ModLog.w("模块 App 处于停用状态，配置不可读")
        val today = dayFormat.format(Date())
        // 今天已经自动跑过就不用提示（没有要发的东西）
        if (lastRunDay(context) == today) return
        hintModuleStoppedOncePerDay(context, today)
    }

    /** 模块 App 是否被系统置为「停用」（覆盖安装 / force-stop 之后）。 */
    private fun isModuleStopped(context: Context): Boolean =
        runCatching {
            val flags = context.packageManager.getApplicationInfo(MODULE_PACKAGE, 0).flags
            (flags and android.content.pm.ApplicationInfo.FLAG_STOPPED) != 0
        }.getOrDefault(false)

    private fun stoppedHintDayFile(context: Context) = java.io.File(context.filesDir, "spark_module_stopped_hint_day")

    /** 确认停用后，提示用户打开一次；每天最多一次，避免反复打扰。 */
    private fun hintModuleStoppedOncePerDay(
        context: Context,
        today: String,
    ) {
        val file = stoppedHintDayFile(context)
        if (runCatching { file.readText().trim() }.getOrDefault("") == today) return
        runCatching { file.writeText(today) }
        com.worldmargin.autospark.core.DouToastHelper.show(
            context,
            "（星火燎原：模块 App 被系统停用，请打开一次）",
        )
    }

    /**
     * 模块 App 进程不在、且这次也没被拉起来时提示一次（每天最多一次）。
     *
     * 常见原因是机型把「关联启动」关掉了：vivo / iQOO 在
     * 「设置 → 应用 → 星火燎原 → 设备管理 → 关联启动」，关着时宿主调 provider 会被拒。
     * 打开一次 App 也能顶一阵。本模块**不需要**「自启动」。
     */
    private fun hintModuleUnreachableOncePerDay(context: Context) {
        val today = dayFormat.format(Date())
        val file = java.io.File(context.filesDir, "spark_module_unreachable_hint_day")
        if (runCatching { file.readText().trim() }.getOrDefault("") == today) return
        runCatching { file.writeText(today) }
        com.worldmargin.autospark.core.DouToastHelper.show(
            context,
            "（星火燎原：模块未运行，请允许「关联启动」或打开一次 App）",
        )
    }

    /** 手动刷新一次并通知界面（广播接收线程）。 */
    private fun refreshAndNotify(context: Context) {
        wakeModule(context)
        val outcome = refreshSnapshot(context)
        HostTrace.add(context, HostTrace.CAT_RUN, if (outcome.ok) "手动刷新成功：${outcome.detail}" else "手动刷新失败：${outcome.detail}")
        if (!outcome.ok) return
        runCatching { context.sendBroadcast(com.worldmargin.autospark.core.CallGuard.stamp(Intent(ConfigContract.ACTION_SNAPSHOT_UPDATED))) }
            .onFailure { ModLog.e("快照更新广播发送失败", it) }
    }

    // ------------------------------------------------------------ 跨天值守

    /** 值守用的主线程 Handler：只在抖音有可见 Activity 时挂任务。 */
    private val watcherHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 当前是否有可见 Activity（用 started 计数判断）。 */
    private val visibleActivities = java.util.concurrent.atomic.AtomicInteger(0)

    /** 本轮是否由定时自启（alarm fork）触发——只有自启才允许跑完自杀。 */
    private val autoWakeTriggered = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 定时自启跑完续火花后，若用户没在用抖音（无可见 Activity）就自杀进程省电：
     * 保证下次 alarm fork 出的是全新进程 → 注入 hook 必然重新跑 → 续火花必然执行。
     * 用户正在刷抖音（visibleActivities>0）或手动打开（无自启标记）时绝不自杀。
     */
    private fun suicideIfIdle(context: Context) {
        val visible = visibleActivities.get()
        val auto = autoWakeTriggered.get()
        fun trace(msg: String) {
            ModLog.i(msg)
            runCatching { java.io.File(context.filesDir, "autostart_trace.log").appendText("${System.currentTimeMillis()} $msg\n") }
        }
        if (!auto || visible > 0) {
            trace("自启后不自杀：auto=$auto visible=$visible")
            return
        }
        // 给日志落盘一点时间，再杀自己
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            trace("自启完成且无可见 Activity，自杀进程省电")
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 200)
    }

    /** 值守是否已经挂上（避免重复注册生命周期回调）。 */
    private val watcherInstalled = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 自动任务互斥：上一轮没跑完就不再起新的。 */
    private val autoRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 发送互斥：启动补跑 / 前台补跑 / 手动发送之间只允许一轮在跑，避免同一会话发两条。 */
    private val renewRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 上次把快照写回 App 的时间（前台切换很频，限一下频）。 */
    @Volatile
    private var lastSnapshotPushMs = 0L

    /** 前台刷新间隔：1 分钟内不重复写。 */
    private const val SNAPSHOT_PUSH_INTERVAL_MS = 60_000L

    /** 心跳刷新间隔：模块 App 用 hostAliveAt 判断抖音是否在运行。 */
    private const val HOST_TOUCH_INTERVAL_MS = 15_000L

    /** 回前台扫描间隔：避免快速切换界面时重复扫描。 */
    private const val FOREGROUND_SCAN_INTERVAL_MS = 10_000L

    /** 自动任务刚跑完的这段时间内，回前台不再重复扫描。 */
    private const val FOREGROUND_SCAN_AFTER_AUTO_MS = 60_000L

    @Volatile
    private var lastHostTouchMs = 0L

    @Volatile
    private var lastForegroundScanMs = 0L

    @Volatile
    private var lastAutoRunMs = 0L

    /** 回到前台时刷新 hostAliveAt。 */
    private fun touchHostIfStale(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastHostTouchMs < HOST_TOUCH_INTERVAL_MS) return
        lastHostTouchMs = now
        ConfigClient.touchHost(context, now)
    }

    private var watcherContext: Context? = null

    /** 「上次自动跑完的日期」落在抖音自己的目录里，跟着抖音的数据走。 */
    private fun lastRunFile(context: Context) = java.io.File(context.filesDir, "spark_last_auto_day")

    private fun lastRunDay(context: Context): String =
        runCatching { lastRunFile(context).readText().trim() }.getOrDefault("")

    private fun markRunDay(
        context: Context,
        day: String,
    ) {
        runCatching { lastRunFile(context).writeText(day) }
    }

    /**
     * 挂上值守：抖音有 Activity 可见时按时间自动升级检查频率。
     *
     * 平时不轮询 —— 只在 23:30 之后才密集检查，白天几乎零开销。
     */
    fun startDayWatcher(application: android.app.Application) {
        if (!watcherInstalled.compareAndSet(false, true)) return
        val context = application.applicationContext ?: application
        watcherContext = context
        application.registerActivityLifecycleCallbacks(
            object : android.app.Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
                override fun onActivityResumed(activity: android.app.Activity) {
                    // 供扫描进度浮层挂载（DexKit 首次扫描时实时更新）
                    com.worldmargin.autospark.host.ScanProgress.attach(activity)
                    runCatching { com.worldmargin.autospark.host.HostNotice.maybeShow(activity) }
                }

                override fun onActivityPaused(activity: android.app.Activity) = Unit

                override fun onActivityStarted(activity: android.app.Activity) {
                    val enteredForeground = visibleActivities.getAndIncrement() == 0
                    // 回到前台：刷新心跳；从后台切回来时扫一轮，页内切换只刷快照
                    Thread {
                        touchHostIfStale(context)
                        if (enteredForeground) scanOnForeground(context) else pushSnapshotIfStale(context)
                        autoRunIfDayChanged(context)
                    }.start()
                    rescheduleWatcher()
                }

                override fun onActivityStopped(activity: android.app.Activity) {
                    if (visibleActivities.decrementAndGet() <= 0) {
                        visibleActivities.set(0)
                        watcherHandler.removeCallbacksAndMessages(null)
                    }
                }

                override fun onActivitySaveInstanceState(
                    activity: android.app.Activity,
                    outState: android.os.Bundle,
                ) = Unit

                override fun onActivityDestroyed(activity: android.app.Activity) = Unit
            },
        )
    }

    /** 按当前时间和可见性重排下一次检查（这就是"每次唤醒界面检查条件、切换定时器"）。 */
    private fun rescheduleWatcher() {
        val context = watcherContext ?: return
        watcherHandler.removeCallbacksAndMessages(null)
        if (visibleActivities.get() <= 0) return
        watcherHandler.postDelayed(
            {
                Thread { autoRunIfDayChanged(context) }.start()
                rescheduleWatcher()
            },
            watcherDelayMs(),
        )
    }

    /** 离零点越近检查越密：平时一次等到 23:30，之后每分钟，23:58 起每 5 秒。 */
    private fun watcherDelayMs(): Long {
        val calendar = java.util.Calendar.getInstance()
        val minutes = calendar.get(java.util.Calendar.HOUR_OF_DAY) * 60 + calendar.get(java.util.Calendar.MINUTE)
        val lateWindow = 23 * 60 + 58
        val eveningStart = 23 * 60 + 30
        val earlyWindow = 5
        return when {
            // 零点前后：5 秒一次，抓住跨天的那一刻
            minutes >= lateWindow || minutes < earlyWindow -> 5_000L
            // 23:30 之后：每分钟
            minutes >= eveningStart -> 60_000L
            // 其余时间：一次性等到 23:30，中间不轮询
            else -> ((eveningStart - minutes).toLong() * 60_000L).coerceAtLeast(60_000L)
        }
    }

    /** 今天还没自动跑过就跑一轮（自动任务，遵守总开关）。 */
    private fun autoRunIfDayChanged(context: Context) {
        val today = dayFormat.format(Date())
        if (lastRunDay(context) == today) return
        if (!autoRunning.compareAndSet(false, true)) return
        try {
            // 先把快照写回模块 App：跨天补跑不需要用户打开 App 也能看到最新数据
            pushSnapshotToModule(context)
            // 跨天补跑：有 lastRunDay 保证一天只跑一次，这时弹一次 toast 告知结果
            val summary = runRenew(context, respectEnabled = true, toast = true)
            if (summary.optBoolean("ok")) {
                markRunDay(context, today)
                lastAutoRunMs = System.currentTimeMillis()
                val sent = summary.optJSONArray("sent")?.length() ?: 0
                HostTrace.add(context, HostTrace.CAT_RUN, "跨天补跑完成：已发 $sent 个")
            }
            // 发完再刷一次：状态 / 已发记录都变了
            pushSnapshotToModule(context, attempts = 2)
        } catch (error: Throwable) {
            ModLog.e("跨天补跑失败", error)
        } finally {
            autoRunning.set(false)
        }
    }

    /**
     * 回到前台时扫一轮：刷新快照并计算待发（界面切换限流，自动任务刚跑完也不再扫）。
     *
     * 扫描结果由 runRenew 里的 Toast 提示；配置读不到或 IM 未就绪时静默跳过，不打扰用户。
     */
    private fun scanOnForeground(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastForegroundScanMs < FOREGROUND_SCAN_INTERVAL_MS) return
        if (now - lastAutoRunMs < FOREGROUND_SCAN_AFTER_AUTO_MS) return
        lastForegroundScanMs = now
        if (renewRunning.get()) return
        val outcome = refreshSnapshot(context)
        if (!outcome.ok) return
        val summary = runRenew(context, respectEnabled = true)
        if (summary.optBoolean("ok")) lastAutoRunMs = System.currentTimeMillis()
    }

    /**
     * 回到前台时刷新一下 App 里的快照（限流）。
     *
     * 以前只有「今天还没自动跑过」时才会刷，白天对方回复了、火花变成已续，
     * App 里还是早上那份旧数据（表现就是「明明已续了还算待对方回复」）。
     */
    private fun pushSnapshotIfStale(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastSnapshotPushMs < SNAPSHOT_PUSH_INTERVAL_MS) return
        lastSnapshotPushMs = now
        pushSnapshotToModule(context, attempts = 3)
    }

    /**
     * 把当前会话快照写回模块 App（就是界面里看到的那份缓存）。
     *
     * IM 没就绪就短退避重试几次；写入走的是 ContentProvider，
     * 所以**不需要用户打开 App**。
     */
    private fun pushSnapshotToModule(
        context: Context,
        attempts: Int = 6,
    ): Boolean {
        wakeModule(context)
        var attempt = 0
        while (true) {
            val outcome = refreshSnapshot(context)
            if (outcome.ok) {
                HostTrace.add(context, HostTrace.CAT_SNAPSHOT, "已同步到 App：${outcome.detail}")
                return true
            }
            attempt++
            if (attempt >= attempts) {
                HostTrace.add(context, HostTrace.CAT_ERROR, "快照同步失败：${outcome.detail}")
                return false
            }
            runCatching { Thread.sleep(RETRY_DELAY_MS) }
        }
    }

    /**
     * 扫描并发送一轮。
     *
     * @param respectEnabled 是否遵守总开关（自动触发时为 true，手动运行不考虑）
     * @param only 只处理这些会话（手动发送时用）；为空表示按抖音判定挑「需要续」的
     * @param ignoreSentToday 忽略「今日已发」记录（手动发送可以再发一次）
     */
    fun runRenew(
        context: Context,
        respectEnabled: Boolean,
        only: Set<String> = emptySet(),
        ignoreSentToday: Boolean = false,
        toast: Boolean = false,
    ): JSONObject {
        // 同一时刻只允许一轮：否则「启动补跑 + 前台补跑」会各发一次
        if (!renewRunning.compareAndSet(false, true)) return error("上一轮还在发送，请稍候")
        return try {
            runRenewLocked(context, respectEnabled, only, ignoreSentToday, toast)
        } finally {
            renewRunning.set(false)
        }
    }

    private fun runRenewLocked(
        context: Context,
        respectEnabled: Boolean,
        only: Set<String> = emptySet(),
        ignoreSentToday: Boolean = false,
        toast: Boolean = false,
    ): JSONObject {
        // 兜底闸门：未通过签名校验（且未授权）时不读配置、不碰会话、不发消息
        if (!AuthGate.allowed(context)) return error("签名校验未通过（模块可能被改包）")
        val config = ConfigClient.read(context) ?: return error("配置读取失败（模块未安装或未启用）")
        if (respectEnabled && !config.enabled) return error("总开关未开启")
        if (AccountBridge.getCurrentUserId().isNullOrBlank()) return error("未登录")

        val conversations = loadConversations() ?: return error("会话列表获取失败（IM 未初始化或链路变动）")
        // 空列表是 IM 还没加载完，不等于「今天没有要续的」：当成成功会让当天不再重试
        if (conversations.length() == 0) return error("会话列表还没加载完（0 条），稍后再试")
        val today = dayFormat.format(Date())

        val sent = JSONArray()
        val skipped = JSONArray()
        val failed = JSONArray()
        // 脚本对沙盒与宏的改动：这一轮跑完再统一落盘
        val pendingSandbox = mutableListOf<com.worldmargin.autospark.app.config.SandboxVar>()
        val pendingSandboxDeletes = mutableListOf<Pair<String, String>>()
        val macroOps = mutableListOf<SparkScriptEngine.MacroOp>()

        // 第一遍：只筛选，不发送 —— 先算出这轮「待续」有几个，提示要用它
        val candidates = mutableListOf<JSONObject>()
        for (index in 0 until conversations.length()) {
            val conversation = conversations.optJSONObject(index) ?: continue
            val isGroup = conversation.optBoolean("isGroup")
            val conversationId = conversation.optString("conversationId")
            if (conversationId.isEmpty()) continue
            if (only.isNotEmpty()) {
                // 手动点名：只发这些，不再看抖音判定与手动归属
                if (conversationId !in only) continue
            } else {
                // 群聊默认不参与自动发送：只有被手动移进「已选目标」才发（界面里群聊单独一张卡片）
                if (isGroup && conversationId !in config.forcedRenew) continue
                // 「需要续」来自抖音判定，可被管理界面的手动移动覆盖
                if (conversationId in config.forcedSkip) continue
                val spark = conversation.optJSONObject("spark")
                val needsRenewal =
                    conversationId in config.forcedRenew ||
                        (spark?.optBoolean("hasSpark") == true && spark.optBoolean("needsRenewal"))
                if (!needsRenewal) continue
            }
            candidates += conversation
        }
        if (candidates.isEmpty()) {
            if (toast) com.worldmargin.autospark.core.DouToastHelper.show(context, "（今日已无需发送）")
            return JSONObject()
                .put("ok", true)
                .put("today", today)
                .put("sent", sent)
                .put("skipped", skipped)
                .put("failed", failed)
        }
        // 待续拆两层：
        //  待发        = 这轮确实要发的（今天还没发）
        //  待对方回复 = 今天已经发过、火花还是灰的（state 2/3）—— 已经互动过的（state=1）不算
        // （手动移进「已选目标」的会议即使已续也在 candidates 里，所以这里要按 state 过滤一遍）
        val waitingReply =
            candidates.count { conv ->
                val spark = conv.optJSONObject("spark")
                config.sentDays[conv.optString("conversationId")] == today &&
                    spark != null &&
                    spark.optInt("state", -1) in 2..3
            }
        val toSend = candidates.count { config.sentDays[it.optString("conversationId")] != today }
        val pendingHint =
            if (waitingReply == 0) {
                "（有 $toSend 个待发）"
            } else {
                "（待发 $toSend 个 · 待对方回复 $waitingReply 个）"
            }
        if (toast) com.worldmargin.autospark.core.DouToastHelper.show(context, pendingHint)

        // 第二遍：真正发送
        // 同一轮里同一个会话只发一次：IM 列表万一返回重复项，也不会发两条
        val sentThisRun = mutableSetOf<String>()
        for (conversation in candidates) {
            val isGroup = conversation.optBoolean("isGroup")
            val conversationId = conversation.optString("conversationId")
            if (!sentThisRun.add(conversationId)) continue
            // 每发一条前重新读一次：并发的那一轮可能刚把 sentDays 写掉
            val alreadySentToday =
                !ignoreSentToday && ConfigClient.read(context)?.sentDays?.get(conversationId) == today
            if (alreadySentToday) {
                skipped.put(JSONObject().put("conversationId", conversationId).put("reason", "今日已发送"))
                continue
            }

            val name = displayName(conversation)
            val script = scriptFor(config, conversationId)
            if (script.isEmpty()) {
                // 没写文案、也没挂宏：这个会话确实没东西可发
                skipped.put(JSONObject().put("conversationId", conversationId).put("name", name).put("reason", "没有文案"))
                continue
            }
            val spark = conversation.optJSONObject("spark")
            val rendered =
                runCatching {
                    SparkScriptEngine.renderFull(
                        com.worldmargin.autospark.app.script.TemplateVarPrelude.of(
                            config.templateVarsFor(conversationId),
                        ) + script,
                        buildVariables(conversation, spark),
                        sandboxEnv(config, conversationId, conversations, only, ignoreSentToday),
                        templateNameOf(config, conversationId),
                        parentTemplateNameOf(config, conversationId),
                        context,
                    )
                }
                    .getOrElse { error ->
                        if (error is EmptyResultException) {
                            // 空结果 = 这条不发（跳过，不算失败），但还是把 Skipped 回给脚本注册的回调
                            skipped.put(
                                JSONObject().put("conversationId", conversationId).put("name", name)
                                    .put("reason", "没有内容"),
                            )
                            fireResultCallbacks(
                                error.callbacks, conversationId, SparkScriptEngine.SEND_SKIPPED, "没有内容",
                                pendingSandbox, pendingSandboxDeletes, macroOps,
                            )
                        } else {
                            failed.put(
                                JSONObject().put("conversationId", conversationId).put("name", name)
                                    .put("error", error.message ?: error.toString()),
                            )
                        }
                        continue
                    }
            pendingSandbox.addAll(rendered.sandboxWrites)
            pendingSandboxDeletes.addAll(rendered.sandboxDeletes.map { it.owner to it.key })
            // 脚本没给目标就默认当前会话
            macroOps +=
                rendered.macroOps.map { op -> if (op.targetId.isBlank()) op.copy(targetId = conversationId) else op }
            val text = rendered.text
            val segments =
                rendered.segments.ifEmpty {
                    listOf(SparkScriptEngine.SendSegment("text", text = text))
                }
            val segResults = org.json.JSONArray()
            var sentText = false
            var textOk = true
            var firstReason = ""
            var lastMsgId = 0L
            segments.forEach { seg ->
                if (seg.kind == "text") {
                    val outcome =
                        runCatching { JSONObject(ImMsgBridge.sendTextJson(conversationId, seg.text, 0L, "")) }.getOrNull()
                    val ok = outcome != null && outcome.optBoolean("ok")
                    if (ok) {
                        sentText = true
                        lastMsgId = outcome?.optLong("msgId") ?: 0L
                    } else {
                        textOk = false
                        if (firstReason.isEmpty()) {
                            firstReason = outcome?.optString("error")?.takeIf { it.isNotBlank() } ?: "发送失败"
                        }
                    }
                    segResults.put(
                        JSONObject().put("handle", seg.handle).put("kind", "text").put("ok", ok)
                            .put("reason", if (ok) "" else firstReason),
                    )
                } else {
                    val stickerContent = stickerContentFor(context, seg.name)
                    if (stickerContent.isEmpty()) {
                        if (firstReason.isEmpty()) firstReason = "暂不支持的贴纸：${seg.name}"
                        segResults.put(
                            JSONObject().put("handle", seg.handle).put("kind", "sticker").put("ok", false)
                                .put("name", seg.name).put("reason", "暂不支持的贴纸"),
                        )
                    } else {
                        val outcome =
                            runCatching {
                                JSONObject(
                                    com.worldmargin.autospark.host.im.ImMsgBridge.sendStickerJson(
                                        conversationId,
                                        stickerContent,
                                    ),
                                )
                            }.getOrNull()
                        val ok = outcome != null && outcome.optBoolean("ok")
                        if (!ok && firstReason.isEmpty()) {
                            firstReason = outcome?.optString("error")?.takeIf { it.isNotBlank() } ?: "贴纸发送失败"
                        }
                        segResults.put(
                            JSONObject().put("handle", seg.handle).put("kind", "sticker").put("ok", ok)
                                .put("name", seg.name)
                                .put("reason", if (ok) "" else (outcome?.optString("error") ?: "贴纸发送失败")),
                        )
                    }
                }
            }
            val success = textOk && sentText
            val reason = if (success) "" else firstReason.ifBlank { "发送失败" }
            fireResultCallbacks(
                rendered.callbacks,
                conversationId,
                if (success) SparkScriptEngine.SEND_SUCCEED else SparkScriptEngine.SEND_FAILED,
                reason,
                pendingSandbox,
                pendingSandboxDeletes,
                macroOps,
                segmentsJson = segResults.toString(),
            )
            if (success) {
                ConfigClient.markSent(context, conversationId, today)
                sent.put(
                    JSONObject().put("conversationId", conversationId).put("name", name)
                        .put("text", text).put("msgId", lastMsgId),
                )
            } else {
                failed.put(
                    JSONObject().put("conversationId", conversationId).put("name", name)
                        .put("error", firstReason.ifBlank { "发送失败" }),
                )
            }
        }

        applyScriptMutations(context, config, pendingSandbox, pendingSandboxDeletes, macroOps)
        val skippedCount = skipped.length()
        if (toast) com.worldmargin.autospark.core.DouToastHelper.show(
            context,
            "（星火燎原：已发 ${sent.length()} 个" +
                (if (skippedCount > 0) "，跳过 $skippedCount 个" else "") +
                "，失败 ${failed.length()} 个）",
        )

        return JSONObject()
            .put("ok", true)
            .put("today", today)
            .put("sent", sent)
            .put("skipped", skipped)
            .put("failed", failed)
    }

    /**
     * 把抖音自己的小表情资源同步给模块 App。
     *
     * 资源随抖音版本变化，所以不打包：宿主比对版本，变了就分片推给模块 App，
     * App 写在 files/emoji/<version>/ 下，编辑器面板直接读这份缓存。
     *
     * 什么时候调用由 [ResourceSync] 决定（模块更新 / 抖音更新 / 过期）。
     *
     * @return 是否已完成：版本本来就一致、或整包推完为 true；中途失败 false（下次启动继续补）
     */
    internal fun syncEmojiAssets(context: Context): Boolean =
        runCatching {
            val root = java.io.File(context.dataDir, "small_emoji_res")
            val emojiDir =
                root.listFiles()
                    ?.mapNotNull { java.io.File(it, "emoji_android").takeIf { d -> d.isDirectory } }
                    ?.firstOrNull() ?: return@runCatching true
            val info = java.io.File(emojiDir, "info.json")
            if (!info.isFile) return@runCatching true
            val json = org.json.JSONObject(info.readText())
            val version = json.optString("id")
            if (version.isBlank()) return@runCatching true
            if (ConfigClient.emojiVersion(context) == version) return@runCatching true
            val stickers = json.optJSONArray("stickers") ?: return@runCatching true
            val staticDir = java.io.File(emojiDir, "static")
            val catalog = org.json.JSONArray()
            val files = mutableListOf<Pair<String, java.io.File>>()
            for (i in 0 until stickers.length()) {
                val item = stickers.optJSONObject(i) ?: continue
                if (item.optInt("hide", 0) == 1) continue
                val uri = item.optString("uri")
                if (uri.isBlank()) continue
                val file = java.io.File(staticDir, uri)
                if (!file.isFile) continue
                var name = item.optString("show_name").trim()
                val display = item.optString("display_name").trim()
                if (name.isEmpty() && display.startsWith("[") && display.endsWith("]")) {
                    name = display.substring(1, display.length - 1)
                }
                if (name.isEmpty()) continue
                val code = if (display.startsWith("[") && display.endsWith("]")) display else "[$name]"
                catalog.put(org.json.JSONObject().put("code", code).put("name", name).put("file", uri))
                files += uri to file
            }
            if (files.isEmpty()) return@runCatching true

            val buffer = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(buffer).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("catalog.json"))
                zip.write(catalog.toString().toByteArray())
                zip.closeEntry()
                files.forEach { (name, file) ->
                    zip.putNextEntry(java.util.zip.ZipEntry(name))
                    zip.write(file.readBytes())
                    zip.closeEntry()
                }
            }
            val bytes = buffer.toByteArray()
            val chunkSize = 400 * 1024
            val total = (bytes.size + chunkSize - 1) / chunkSize
            var lastShown = 0
            var sentChunks = 0
            for (index in 0 until total) {
                val from = index * chunkSize
                val to = minOf(from + chunkSize, bytes.size)
                val piece = bytes.copyOfRange(from, to)
                var ok = false
                // 每片最多重试 3 次；写入按 offset 覆盖，重试不会把 zip 写坏
                for (attempt in 1..3) {
                    if (ConfigClient.putEmojiChunk(context, version, index, total, from.toLong(), piece)) {
                        ok = true
                        break
                    }
                    runCatching { Thread.sleep(200L) }
                }
                if (!ok) {
                    HostTrace.add(context, HostTrace.CAT_ERROR, "表情资源同步中断（第 ${index + 1}/$total 片）")
                    // 首片就失败通常是模块 App 处于停用状态：静默等下次启动重试
                    if (sentChunks > 0) {
                        com.worldmargin.autospark.core.DouToastHelper.show(context, "（星火燎原：表情更新中断，下次重试）")
                    }
                    return@runCatching false
                }
                sentChunks++
                val percent = ((index + 1) * 100) / total
                if (sentChunks >= 1 && (percent - lastShown >= 10 || index == total - 1)) {
                    lastShown = percent
                    com.worldmargin.autospark.core.DouToastHelper.show(context, "（星火燎原：正在更新表情 $percent%）")
                }
            }
            com.worldmargin.autospark.core.DouToastHelper.show(context, "（星火燎原：表情已更新，共 ${files.size} 个）")
            HostTrace.add(context, HostTrace.CAT_RESOURCE, "表情资源已同步：${files.size} 个（版本 $version，$total 片）")
            true
        }.getOrDefault(false)

    /** 打开抖音后延迟自动执行一次（总开关关闭时内部直接返回），并刷新会话快照。 */
    fun scheduleOnAppStart() {
        val context = HostRuntime.context ?: return
        if (!AuthGate.allowed(context)) {
            ModLog.w("签名校验未通过，跳过自动续火花")
            return
        }
        Thread(
            {
                // 只有【用户主动打开抖音】这次启动才弹 toast；
                // 定时自启（alarm fork，无人值守）不弹，避免打扰。
                // 从后台切回 / 页内切换走的是 scanOnForeground / pushSnapshot，都不弹。
                val showToast = !autoWakeTriggered.get()
                wakeModule(context)
                // 表情 / 贴纸目录 / 贴纸图：按「刷新时机」触发，拉全后不再每次启动都查
                runCatching { ResourceSync.maybeSync(context) }
                HostTrace.start(context, "进程启动：已安排探测 IM 就绪")
                runCatching {
                    Thread.sleep(START_DELAY_MS)
                    // 抖音版本变化、符号缓存失效时先完成 DexKit 扫描，扫描完再继续刷新。
                    // 用户主动打开：等 Activity 就绪后扫描并显示实时进度浮层（有地方挂）；
                    // 定时自启（无人值守）：不等 Activity、不显示浮层，直接扫描。
                    if (showToast) com.worldmargin.autospark.host.ScanProgress.awaitActivity(4_000L)
                    com.worldmargin.autospark.host.im.ObfsCache.ensureReady(context) { text ->
                        if (showToast) com.worldmargin.autospark.host.ScanProgress.show(text)
                    }
                    if (showToast) com.worldmargin.autospark.host.ScanProgress.dismiss()
                    // 冷启动时 IM 可能还没就绪，会话列表取不到就退避重试
                    var attempt = 0
                    var outcome = refreshSnapshot(context)
                    while (!outcome.ok) {
                        attempt++
                        // 探测很密，每 4 次记一条，避免把宿主轨迹刷满
                        if (attempt % 4 == 0) {
                            HostTrace.add(context, HostTrace.CAT_IM, "第 $attempt 次探测未就绪")
                        }
                        if (attempt >= MAX_ATTEMPTS) {
                            HostTrace.add(context, HostTrace.CAT_ERROR, "探测 $MAX_ATTEMPTS 次仍未就绪，本次跳过")
                            ModLog.i("会话列表未就绪，本次不续火花")
                            // 报结果：不能只弹「正在检测」就没下文
                            if (showToast) com.worldmargin.autospark.core.DouToastHelper.show(
                                context,
                                "（星火燎原：IM 未就绪，本次已跳过）",
                            )
                            return@runCatching
                        }
                        Thread.sleep(RETRY_DELAY_MS)
                        outcome = refreshSnapshot(context)
                    }
                    HostTrace.add(context, HostTrace.CAT_IM, "已就绪（探测 $attempt 次）")
                    val summary = runRenew(context, respectEnabled = true, toast = showToast)
                    if (summary.optBoolean("ok")) {
                        markRunDay(context, dayFormat.format(Date()))
                        val line =
                            "续火花结果：已发 ${summary.optJSONArray("sent")?.length() ?: 0} / " +
                                "跳过 ${summary.optJSONArray("skipped")?.length() ?: 0} / " +
                                "失败 ${summary.optJSONArray("failed")?.length() ?: 0}"
                        HostTrace.add(context, HostTrace.CAT_RUN, "一轮续火花执行完成")
                        ModLog.i(line)
                        // 定时自启跑完，无用户交互则自杀省电（下次 fork 必为全新进程）
                        runCatching { suicideIfIdle(context) }
                    } else {
                        val reason = summary.optString("error").ifBlank { "未知原因" }
                        HostTrace.add(context, HostTrace.CAT_ERROR, "续火花未执行：$reason")
                        ModLog.i("自动续火花未执行：$reason")
                        if (showToast) com.worldmargin.autospark.core.DouToastHelper.show(context, "（星火燎原：$reason）")
                    }
                }.onFailure {
                    if (showToast) com.worldmargin.autospark.host.ScanProgress.dismiss()
                    HostTrace.add(context, HostTrace.CAT_ERROR, "执行异常：${it.message ?: it.toString()}")
                    ModLog.e("自动续火花执行异常", it)
                    if (showToast) com.worldmargin.autospark.core.DouToastHelper.show(context, "（星火燎原：执行异常）")
                }
            },
            "spark-autospark",
        ).apply { isDaemon = true }.start()
    }

    private fun loadConversations(): JSONArray? = fetchConversations().conversations

    /** 单聊会话的火花数据摘进宿主简报：IM 返回了多少条、每条的火花字段与原始负载。 */
    private fun traceConversations(
        context: Context,
        fetched: Fetched,
    ) {
        val conversations = fetched.conversations ?: return
        // 宿主日志只记宿主层面的 IM 概况；会话明细/火花状态/raw 协议串属于业务数据，
        // 由「续火花」页展示，不再写进宿主日志（避免冲掉关键运行事件、也避免泄露昵称）。
        HostTrace.add(context, HostTrace.CAT_IM, "会话列表已返回 ${conversations.length()} 条")
    }

    /** 会话列表 + 失败原因（失败原因会写进宿主简报，便于定位是哪一步断了）。 */
    private class Fetched(
        val conversations: JSONArray?,
        val error: String,
        val total: Int = 0,
    )

    private fun fetchConversations(): Fetched =
        runCatching {
            val json = JSONObject(ImBridge.getConversationsJson(DEFAULT_LIMIT, withSpark = true))
            if (json.optBoolean("ok")) {
                Fetched(json.optJSONArray("conversations"), "", json.optInt("total"))
            } else {
                Fetched(null, json.optString("error").ifBlank { "会话列表读取失败" })
            }
        }.getOrElse { Fetched(null, it.message ?: it.toString()) }

    /** 脚本可见的变量：当日信息 + 对方资料 + 火花字段（全部挂在 ctx 上）。 */
    private fun buildVariables(
        conversation: JSONObject,
        spark: JSONObject?,
    ): Map<String, Any?> {
        val now = Date()
        val nickname = conversation.optString("name")
        val remark = conversation.optString("remarkName")
        return mapOf(
            "date" to dayFormat.format(now),
            "time" to timeFormat.format(now),
            "weekday" to weekday(now),
            "timestamp" to now.time,
            "nickname" to nickname,
            "remark" to remark,
            "name" to remark.ifBlank { nickname },
            "days" to (spark?.optInt("days") ?: 0),
            "state" to (spark?.optInt("state", -1) ?: -1),
            "stateText" to (spark?.optString("stateText") ?: ""),
            "peerUid" to conversation.optString("peerUid"),
            "id" to conversation.optString("conversationId"),
            "conversationId" to conversation.optString("conversationId"),
        )
    }

    private fun displayName(conversation: JSONObject): String {
        val remark = conversation.optString("remarkName")
        return remark.ifBlank { conversation.optString("name") }
    }

    /** 会话身上的标签：`[{id, name}]`（脚本按标签筛选 / 取列表用）。 */
    private fun tagsJson(
        config: SparkConfig,
        conversationId: String,
    ): JSONArray {
        val array = JSONArray()
        config.tagsOf(conversationId).forEach { tag ->
            array.put(JSONObject().put("id", tag.id).put("name", tag.name))
        }
        return array
    }

    private fun weekday(date: Date): String {
        val calendar = Calendar.getInstance().apply { time = date }
        return when (calendar.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "星期一"
            Calendar.TUESDAY -> "星期二"
            Calendar.WEDNESDAY -> "星期三"
            Calendar.THURSDAY -> "星期四"
            Calendar.FRIDAY -> "星期五"
            Calendar.SATURDAY -> "星期六"
            else -> "星期日"
        }
    }

    private fun error(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)
}

/** 一次快照刷新的结果：[detail] 在成功时是会话数，失败时是原因。 */
data class RefreshOutcome(
    val ok: Boolean,
    val detail: String,
)
