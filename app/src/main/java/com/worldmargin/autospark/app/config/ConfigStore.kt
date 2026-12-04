package com.worldmargin.autospark.app.config

import android.content.Context
import com.worldmargin.autospark.app.config.ConfigCodec
import com.worldmargin.autospark.app.config.SparkConfig
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import com.worldmargin.autospark.app.provider.ConfigProvider

/**
 * 配置文件存储：按来源分档，存在模块 App 的私有目录。
 *
 * 仅由模块进程（管理界面 / [com.worldmargin.autospark.app.provider.ConfigProvider]）访问；
 * 抖音进程通过 ContentProvider / 广播跨进程读写。
 *
 * [profile] 为 null 时用管理界面当前选中的档（见 [HostProfile.current]）；
 * IPC 侧显式传调用方来源，避免串档。
 *
 * 内存缓存按**文件修改时间**失效：配置文件可能被外部改掉（备份还原、root 下直接改、
 * 调试时用 adb 写入），只看进程内缓存会读到旧内容、再把旧内容写回去。
 * 缓存按 profile 分开，切档后不会读到另一份的旧对象。
 */
object ConfigStore {
    private const val FILE_NAME = "spark_config.json"
    private const val FILE_NAME_PLAY = "spark_config.play.json"

    private class Cached(
        val config: SparkConfig,
        val stamp: Long,
        val size: Long,
    )

    private val cache = ConcurrentHashMap<String, Cached>()

    private fun resolve(
        context: Context,
        profile: String?,
    ): String =
        when {
            profile == null -> HostProfile.current(context)
            profile in HostProfile.all() -> profile
            else -> HostProfile.DEFAULT
        }

    private fun fileName(profile: String): String = if (profile == HostProfile.PLAY) FILE_NAME_PLAY else FILE_NAME

    @Synchronized
    fun load(
        context: Context,
        profile: String? = null,
    ): SparkConfig {
        val key = resolve(context, profile)
        val file = File(context.filesDir, fileName(key))
        val stamp = if (file.exists()) file.lastModified() else NO_FILE
        val size = if (file.exists()) file.length() else NO_FILE
        val cached = cache[key]
        // 修改时间精度只有秒级：同一秒内的外部改动要靠文件长度一起判断。
        if (cached != null && cached.stamp == stamp && cached.size == size) return cached.config
        if (file.exists()) {
            val decoded = runCatching { ConfigCodec.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
            if (decoded != null) {
                cache[key] = Cached(decoded, stamp, size)
                return decoded
            }
            // 读失败（外部写入半截文件等）时**不要**缓存空配置：否则下一次写回就把配置清空了。
            cached?.let { return it.config }
            return SparkConfig()
        }
        val fresh = SparkConfig()
        cache[key] = Cached(fresh, stamp, size)
        return fresh
    }

    @Synchronized
    fun save(
        context: Context,
        config: SparkConfig,
        profile: String? = null,
    ) {
        val key = resolve(context, profile)
        val name = fileName(key)
        val file = File(context.filesDir, name)
        // 原子写：先写临时文件再改名，避免读到半截内容
        val temp = File(context.filesDir, "$name.tmp")
        temp.writeText(ConfigCodec.encode(config), Charsets.UTF_8)
        if (!temp.renameTo(file)) {
            file.writeText(temp.readText(Charsets.UTF_8), Charsets.UTF_8)
            temp.delete()
        }
        cache[key] = Cached(config, file.lastModified(), file.length())
    }

    /** 读改写，返回新配置；不传 profile 时按当前 UI 选中的档。 */
    fun update(
        context: Context,
        block: (SparkConfig) -> SparkConfig,
    ): SparkConfig = update(context, block, null)

    /** IPC 侧显式指定来源档。单独留一个重载，历史调用点的尾随 lambda 才不会落到 profile 上。 */
    @Synchronized
    fun update(
        context: Context,
        block: (SparkConfig) -> SparkConfig,
        profile: String?,
    ): SparkConfig {
        val next = block(load(context, profile))
        save(context, next, profile)
        return next
    }

    /** 文件不存在时的缓存标记。 */
    private const val NO_FILE = -1L
}
