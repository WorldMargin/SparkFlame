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

package com.worldmargin.autospark.host.im

import android.content.Context
import android.os.Bundle
import com.worldmargin.autospark.app.config.ConfigClient
import com.worldmargin.autospark.core.ModLog
import java.io.File
import java.security.MessageDigest

/**
 * 会话头像：从抖音自己的本地缓存读取后推给模块 App。
 *
 * 模块不申请 INTERNET，AvatarLoader 只读 `cacheDir/avatars/<uid 的 md5>.png`；
 * 缓存会因卸载 / 更新丢掉，且抖音里换头像后内容会变。所以宿主在刷新快照时，
 * 直接从抖音的头像缓存目录按 URL 末段找文件、推给模块覆盖写入：
 *
 * 1. 断网可用 —— 读的是抖音已缓存的图片，不发任何网络请求；
 * 2. 内容变更自动跟上 —— 每次刷新都推，抖音缓存更新后文件字节就变了；
 * 3. 找不到缓存的（抖音还没加载过）跳过，等下次刷新。
 *
 * 抖音缓存目录：`files/tc_effect/aweme/{720x720,100x100}/aweme-avatar/<url 末段>.jpeg`，
 * 两个尺寸目录都可能命中，优先大图。文件名就是头像 URL 的最后一段。
 *
 * key 规则与模块 AvatarLoader.fileName 一致：uid 的 UTF-8 MD5 十六进制。
 */
object AvatarCache {
    /** 抖音头像缓存目录（相对其 files 目录）。720x720 优先，100x100 兜底。 */
    private val DOUYIN_AVATAR_DIRS =
        listOf(
            "tc_effect/aweme/720x720/aweme-avatar",
            "tc_effect/aweme/100x100/aweme-avatar",
        )

    /** 单次 IPC 的图片总量上限，避免撞 binder 的 1MB transaction 限制。 */
    private const val BATCH_BYTES = 200 * 1024

    /**
     * 把抖音已缓存的头像推给模块。返回本次推送的张数。
     *
     * [items] 是 (uid, url) 对：
     * - uid 是稳定标识，用作模块侧缓存 key —— 换头像 / URL 参数变化都不影响命中；
     * - url 只用来在抖音缓存目录里定位文件（文件名就是 URL 末段）。
     */
    fun sync(
        context: Context,
        items: Collection<Pair<String, String>>,
    ): Int {
        if (items.isEmpty()) return 0

        // 抖音的 files 目录：宿主进程跑在抖音内，applicationInfo 就是抖音的
        val filesDir = context.applicationInfo.dataDir?.let { File(it, "files") } ?: return 0
        // 两个缓存目录都可能命中：720x720 优先，找不到再试 100x100（小图也比没有强）
        val sources = DOUYIN_AVATAR_DIRS.map { File(filesDir, it) }.filter { it.isDirectory }
        if (sources.isEmpty()) return 0

        var pushed = 0
        var batch = Bundle()
        var batchBytes = 0
        for ((uid, url) in items) {
            if (uid.isBlank() || url.isBlank()) continue
            // 末段可能带查询参数（?from=...），先去掉。抖音 41.4.0 的 URL 后缀变成 .heic，
            // 但磁盘缓存仍是 .jpeg（URL 后缀与实际编码无关），所以去掉扩展名后统一按 .jpeg 找，
            // 同时保留原名/heic 作为候选，兼容不同版本。
            val name =
                url.trim().substringAfterLast('/').substringBefore('?').takeIf { it.isNotBlank() }
                    ?: continue
            val stem = name.substringBeforeLast('.', name)
            val candidates = listOf(name, "$stem.jpeg", "$stem.jpg", "$stem.heic").distinct()
            val file =
                sources
                    .flatMap { dir -> candidates.map { File(dir, it) } }
                    .firstOrNull { it.isFile } ?: continue
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            if (bytes.isEmpty() || bytes.size > 512 * 1024) continue
            batch.putByteArray(keyOf(uid), bytes)
            batchBytes += bytes.size
            if (batchBytes >= BATCH_BYTES) {
                if (ConfigClient.putAvatars(context, batch)) pushed += batch.keySet().size
                batch = Bundle()
                batchBytes = 0
            }
        }
        if (batch.keySet().isNotEmpty()) {
            if (ConfigClient.putAvatars(context, batch)) pushed += batch.keySet().size
        }
        if (pushed > 0) ModLog.i("头像同步 $pushed 张（按 uid 对应）")
        return pushed
    }

    private fun keyOf(uid: String): String =
        MessageDigest.getInstance("MD5")
            .digest(uid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
