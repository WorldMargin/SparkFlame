package com.worldmargin.autospark.host.bridge

import android.content.Context
import com.worldmargin.autospark.app.config.ConfigClient
import com.worldmargin.autospark.app.config.ConfigStore
import com.worldmargin.autospark.app.config.HostProfile
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 宿主（抖音进程）侧运行简报。
 *
 * 本机 LSPosed 日志与 logcat 都取不到模块内容，宿主进程又无法写模块 App 私有目录，
 * 所以宿主把「自己在做什么、失败在哪一步」写回配置，由管理界面「设置 → 宿主状态」展示。
 *
 * 只记录【宿主进程自身的运行事件】：注入、校验、IM 就绪、快照同步、资源同步、异常。
 * 会话明细、火花统计、raw 样本等属于业务数据，不写这里（在「续火花」页看）。
 *
 * 存储为 JSON 数组字符串（hostNote），每条 {at, round, cat, text}：
 *   - 结构化便于 UI 按分类筛选
 *   - 每轮进程启动 round+1，便于按轮分组
 * 所有写入 @Synchronized + 单次整体替换，避免并发写坏。
 */
object HostTrace {
    private const val MAX_ENTRIES = 80

    /** 日志分类常量（UI 筛选也用这套）。 */
    const val CAT_INJECT = "注入"
    const val CAT_AUTH = "校验"
    const val CAT_IM = "IM"
    const val CAT_SNAPSHOT = "快照"
    const val CAT_RESOURCE = "资源"
    const val CAT_RUN = "运行"
    const val CAT_ERROR = "异常"
    const val CAT_OTHER = "其他"

    private val format = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    /** 新一轮宿主进程：round 自增，写一条「启动」事件。 */
    @Synchronized
    fun start(
        context: Context,
        text: String,
    ) {
        val arr = readArray(context)
        val round = (arr.optJSONObject(0)?.optInt("round", 0) ?: 0) + 1
        appendLocked(context, arr, round, CAT_INJECT, text)
    }

    /** 追加一条带分类的简报。 */
    @Synchronized
    fun add(
        context: Context,
        cat: String,
        text: String,
    ) {
        val arr = readArray(context)
        val round = arr.optJSONObject(0)?.optInt("round", 1) ?: 1
        appendLocked(context, arr, round, cat, text)
    }

    /** 兼容旧调用（无分类 → 其他）。 */
    @Synchronized
    fun add(
        context: Context,
        text: String,
    ) = add(context, CAT_OTHER, text)

    /** 清空宿主日志（宿主进程写：profile 由 sourcePackage 决定）。 */
    @Synchronized
    fun clear(context: Context) {
        ConfigClient.note(context, JSONArray().toString(), System.currentTimeMillis())
    }

    /**
     * UI 侧（模块 App 进程）按当前界面选中的档读日志。
     *
     * 不能用 read()——它走 ConfigClient，同进程直连时 profile 固定 default，
     * 会把 play 档的宿主日志读成国内版的。这里直接按 profile 读对应配置文件。
     */
    @Synchronized
    fun readForUi(context: Context): List<Entry> {
        val profile = HostProfile.current(context)
        val text = ConfigStore.load(context, profile).hostNote
        return parse(text)
    }

    /** UI 侧清日志：只清当前档，不动另一版。 */
    @Synchronized
    fun clearForUi(context: Context) {
        val profile = HostProfile.current(context)
        ConfigStore.update(context, { it.copy(hostNote = "", hostNoteAt = 0L) }, profile)
    }

    private fun parse(text: String): List<Entry> {
        val arr = runCatching { if (text.isBlank()) JSONArray() else JSONArray(text) }.getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                Entry(
                    at = o.optLong("at", 0L),
                    round = o.optInt("round", 1),
                    cat = o.optString("cat", CAT_OTHER),
                    text = o.optString("text", ""),
                )
            }
        }
    }

    private fun appendLocked(
        context: Context,
        arr: JSONArray,
        round: Int,
        cat: String,
        text: String,
    ) {
        arr.put(
            JSONObject()
                .put("at", System.currentTimeMillis())
                .put("round", round)
                .put("cat", cat)
                .put("text", text),
        )
        while (arr.length() > MAX_ENTRIES) arr.remove(0)
        ConfigClient.note(context, arr.toString(), System.currentTimeMillis())
    }

    private fun readArray(context: Context): JSONArray {
        val text = ConfigClient.read(context)?.hostNote.orEmpty()
        return runCatching { if (text.isBlank()) JSONArray() else JSONArray(text) }.getOrDefault(JSONArray())
    }

    /** UI 用：读回结构化条目（新的在前）。 */
    data class Entry(
        val at: Long,
        val round: Int,
        val cat: String,
        val text: String,
    ) {
        val timeText: String get() = format.format(Date(at))
    }

    @Synchronized
    fun read(context: Context): List<Entry> {
        val arr = readArray(context)
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o ->
                Entry(
                    at = o.optLong("at", 0L),
                    round = o.optInt("round", 1),
                    cat = o.optString("cat", CAT_OTHER),
                    text = o.optString("text", ""),
                )
            }
        }.asReversed()
    }
}
