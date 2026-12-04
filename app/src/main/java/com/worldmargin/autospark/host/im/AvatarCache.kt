/*
 * 星火燎原 SparkFlame — 版权声明与贡献者告示
 *
 * 本文件为 v1.7.2 起新增/改写代码，采用 PolyForm Shield License 1.0.0：
 * 允许个人使用、修改与非竞争性再分发；禁止以换皮/套壳/"实用替代品"形式
 * 提供与许可方竞争的产品或服务，竞争性使用须事先取得作者书面授权。
 * 协议全文见 LICENSE-POLYFORM-SHIELD.md、NOTICE。
 */

package com.worldmargin.autospark.host.im

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import com.worldmargin.autospark.app.config.ConfigClient
import com.worldmargin.autospark.app.config.HostProfile
import com.worldmargin.autospark.core.ModLog
import java.io.File
import java.security.MessageDigest

/**
 * 会话头像：从抖音自己的本地缓存读取后推给模块 App。
 *
 * 模块不申请 INTERNET，AvatarLoader 只读 `cacheDir/avatars[_play]/<uid 的 md5>.png`；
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
     * 来源档由本进程包名反查（见 [HostProfile.fromPackage]），广播的 sending uid 会
     * 在模块侧再次按包名校验并决定落盘目录：play 宿主推来的图进 `cache/avatars_play/`。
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
        // 目录不存在（play 版 41.x 用 Fresco cache）不提前返回：下面会走 URL 下载兜底
        val sources = DOUYIN_AVATAR_DIRS.map { File(filesDir, it) }.filter { it.isDirectory }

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
                    .firstOrNull { it.isFile }
            // 缓存查找顺序：国内版 tc_effect 目录 → play 版 Fresco disk cache → URL 下载兜底。
            // Fresco 文件名是 URI hash（与 URL 末段无关），按规则算出来直接读，省一次网络。
            val bytes =
                if (file != null) {
                    runCatching { file.readBytes() }.getOrNull()
                } else {
                    frescoCache(context, url) ?: download(url)
                } ?: continue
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
        if (pushed > 0) {
            ModLog.i("头像同步 $pushed 张（按 uid 对应，来源 ${HostProfile.label(HostProfile.fromPackage(context.packageName))}）")
        }
        return pushed
    }

    /**
     * play 版头像走 Fresco disk cache，文件名不是 URL 末段而是 URI hash：
     *   key = "https://" + URL 的 path（去 host / 去 query）
     *   id  = Base64(SHA-1(key), URL_SAFE | NO_WRAP | NO_PADDING)
     *   目录 = abs(id.hashCode % 100)
     * 两个 root（private / high_frequency）都要试，命中即读——纯本地，不走网络。
     */
    private val FRESCO_ROOTS =
        listOf("im_private_fresco_cache", "im_high_frequency_fresco_cache")

    private fun frescoCache(context: Context, url: String): ByteArray? {
        val path = runCatching { Uri.parse(url).encodedPath }.getOrNull() ?: return null
        val key = "https://$path"
        val id =
            Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest(key.toByteArray(Charsets.UTF_8)),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
            )
        val bucket = Math.abs(id.hashCode() % 100)
        val cacheRoot = context.applicationInfo?.dataDir ?: return null
        for (root in FRESCO_ROOTS) {
            val file =
                File(cacheRoot, "cache/picture/$root/v2.ols100.1/$bucket/$id.cnt")
            if (file.isFile) {
                val bytes = runCatching { file.readBytes() }.getOrNull()
                if (bytes != null && bytes.isNotEmpty() && bytes.size <= 512 * 1024) return bytes
            }
        }
        return null
    }

    /** 按 URL 下载头像字节（本地 tc_effect / Fresco 缓存都没命中时的兜底）。 */
    private fun download(url: String): ByteArray? =
        runCatching {
            val conn = java.net.URL(url).openConnection()
            conn.connectTimeout = 3_000
            conn.readTimeout = 3_000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.getInputStream().use { it.readBytes() }
        }.getOrNull()

    private fun keyOf(uid: String): String =
        MessageDigest.getInstance("MD5")
            .digest(uid.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
