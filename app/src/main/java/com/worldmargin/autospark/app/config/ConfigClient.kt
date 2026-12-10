package com.worldmargin.autospark.app.config

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ResultReceiver
import com.worldmargin.autospark.app.provider.ConfigContract
import com.worldmargin.autospark.app.provider.ConfigOps
import com.worldmargin.autospark.app.config.ConfigCodec
import com.worldmargin.autospark.app.config.HostProfile
import com.worldmargin.autospark.app.config.ConversationSnapshot
import com.worldmargin.autospark.app.config.SparkConfig
import com.worldmargin.autospark.app.provider.ConfigProvider
import com.worldmargin.autospark.core.AuthGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 抖音进程访问配置的客户端（走 ContentResolver → [ConfigProvider]）。
 *
 * 所有方法都会在跨进程失败时安全返回，不抛出——宿主侧调用点只需处理 null/false。
 */
object ConfigClient {
    /**
     * ResultReceiver 的回执线程。调用点可能在主线程同步等结果，用主线程 looper 回调会把自己锁死，
     * 所以单独起一个线程（整个进程只起一次）。
     */
    private val rpcLooper: Looper by lazy {
        HandlerThread("config-rpc").apply { start() }.looper
    }

    /**
     * 显式广播调模块侧的 ConfigOps，同步等 ResultReceiver 回执。
     *
     * 不用 ContentProvider：play 版抖音没有 QUERY_ALL_PACKAGES，看不到模块 App，
     * contentResolver.call 会报 Failed to find provider info；显式广播不受这个限制。
     */
    private fun callViaBroadcast(
        context: Context,
        method: String,
        arg: String?,
        extras: Bundle?,
    ): Bundle? {
        // 同进程（模块 App 自己）：直接调 ConfigOps，不走广播。
        // 否则广播发给自己、主线程在 latch.await 等待，而 receiver 也在主线程分发——
        // 必然等到 3 秒超时；onCreate + onResume 各一次就是 6 秒冷启动卡顿。
        if (context.packageName == AuthGate.MODULE_PACKAGE) {
            return runCatching {
                ConfigOps.call(context, method, arg, extras, android.os.Process.myUid())
                    .takeIf { it.getBoolean(ConfigContract.KEY_OK) }
            }.getOrNull()
        }
        val latch = CountDownLatch(1)
        var result: Bundle? = null
        val receiver =
            object : ResultReceiver(Handler(rpcLooper)) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    result = resultData
                    latch.countDown()
                }
            }

        val intent =
            Intent(ConfigContract.ACTION_RPC)
                .setPackage(AuthGate.MODULE_PACKAGE)
                .putExtra(ConfigContract.KEY_METHOD, method)
                .putExtra(ConfigContract.KEY_ARG, arg)
                .putExtra(ConfigContract.KEY_EXTRAS, extras)
                .putExtra(ConfigContract.KEY_RECEIVER, receiver)
                // 自报来源包名：模块侧按此分档，避免 uid 反查在部分 ROM 上失效落错档
                .putExtra(ConfigContract.KEY_SOURCE_PACKAGE, context.packageName)
                .let { com.worldmargin.autospark.core.CallGuard.stamp(it) }
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)

        val sent = runCatching { context.sendBroadcast(intent); true }.getOrDefault(false)
        // 模块进程冷启动 + 广播分发 + 回执，3 秒还没回来就按通道不可用处理
        if (!sent || !latch.await(3, TimeUnit.SECONDS)) return null
        // 与原 contentResolver.call 的调用方语义一致：失败 / 未知方法的 bundle 视为不可达
        return result?.takeIf { it.getBoolean(ConfigContract.KEY_OK) }
    }

    fun read(context: Context): SparkConfig? =
        runCatching {
            val result = callViaBroadcast(context, ConfigContract.METHOD_READ, null, null)
            val json = result?.getString(ConfigContract.KEY_JSON) ?: return null
            ConfigCodec.decode(json)
        }.getOrNull()

    fun write(
        context: Context,
        config: SparkConfig,
    ): Boolean =
        runCatching {
            val extras = Bundle().apply { putString(ConfigContract.KEY_JSON, ConfigCodec.encode(config)) }
            callViaBroadcast(context, ConfigContract.METHOD_WRITE, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /**
     * 用户在 App 里是否已「无视风险」授权改包版本继续使用。
     *
     * 返回 null = 通道不可达（模块 App 被停用 / 从没启动过），调用方按未授权处理。
     */
    fun sigAccepted(context: Context): Boolean? =
        runCatching {
            val result = callViaBroadcast(context, ConfigContract.METHOD_SIG_STATE, null, null)
                ?: return null
            if (!result.getBoolean(ConfigContract.KEY_OK)) return null
            result.getBoolean(ConfigContract.KEY_ACCEPTED)
        }.getOrNull()

    fun markSent(
        context: Context,
        conversationId: String,
        day: String,
    ): Boolean =
        runCatching {
            val extras = Bundle().apply { putString(ConfigContract.KEY_DAY, day) }
            callViaBroadcast(context, ConfigContract.METHOD_MARK_SENT, conversationId, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 写入宿主侧运行简报（管理界面的「设置 → 宿主状态」直接读配置里的这份文本）。 */
    fun note(
        context: Context,
        text: String,
        at: Long,
    ): Boolean =
        runCatching {
            val extras = Bundle().apply { putLong(ConfigContract.KEY_TIME, at) }
            callViaBroadcast(context, ConfigContract.METHOD_NOTE, text, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 触发一次数据保留清理（宿主写完全快照后调用）。 */
    fun prune(
        context: Context,
        now: Long,
    ): Boolean =
        runCatching {
            val extras = Bundle().apply { putLong(ConfigContract.KEY_TIME, now) }
            callViaBroadcast(context, ConfigContract.METHOD_PRUNE, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 刷新宿主存活时间戳（宿主进程每次响应指令时调用）。 */
    fun touchHost(
        context: Context,
        at: Long,
    ): Boolean =
        runCatching {
            val extras = Bundle().apply { putLong(ConfigContract.KEY_TIME, at) }
            callViaBroadcast(context, ConfigContract.METHOD_TOUCH_HOST, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    fun putSnapshots(
        context: Context,
        snapshots: List<ConversationSnapshot>,
    ): Boolean =
        runCatching {
            val extras =
                Bundle().apply {
                    putString(ConfigContract.KEY_JSON, ConfigCodec.encodeSnapshots(snapshots).toString())
                }
            callViaBroadcast(context, ConfigContract.METHOD_PUT_SNAPSHOTS, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 已同步的抖音表情资源版本。 */
    fun emojiVersion(context: Context): String? =
        runCatching {
            callViaBroadcast(context, ConfigContract.METHOD_EMOJI_VERSION, null, null)
                ?.getString(ConfigContract.KEY_VERSION)
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()

    /** 推送一批头像图片（key = URL 的 MD5）。 */
    fun putAvatars(
        context: Context,
        images: Bundle,
    ): Boolean =
        runCatching {
            val extras = Bundle().apply { putBundle(ConfigContract.KEY_IMAGES, images) }
            callViaBroadcast(context, ConfigContract.METHOD_PUT_AVATARS, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 推送一批表情资源（版本 + 分片序号 + JSON 负载）。 */
    fun putEmojiChunk(
        context: Context,
        version: String,
        index: Int,
        total: Int,
        offset: Long,
        bytes: ByteArray,
    ): Boolean =
        runCatching {
            val extras =
                Bundle().apply {
                    putString(ConfigContract.KEY_VERSION, version)
                    putInt(ConfigContract.KEY_INDEX, index)
                    putInt(ConfigContract.KEY_TOTAL, total)
                    putLong(ConfigContract.KEY_OFFSET, offset)
                    putByteArray(ConfigContract.KEY_BYTES, bytes)
                }
            callViaBroadcast(context, ConfigContract.METHOD_PUT_EMOJI_CHUNK, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 保存互动贴纸目录到模块缓存。 */
    fun putStickers(
        context: Context,
        json: String,
        moduleVersion: String,
        douyinVersion: String,
    ): Boolean =
        runCatching {
            val extras =
                Bundle().apply {
                    putString(ConfigContract.KEY_JSON, json)
                    putString("moduleVersion", moduleVersion)
                    putString("douyinVersion", douyinVersion)
                    putLong("at", System.currentTimeMillis())
                }
            callViaBroadcast(context, ConfigContract.METHOD_PUT_STICKERS, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 贴纸缩略图在模块侧的状态：[version] 为 null 表示一版都没同步过。 */
    data class StickerAssets(
        val version: String?,
        val count: Int,
    )

    /** 查模块侧的缩略图状态（只在必要时用，正常推送不需要先查）。 */
    fun stickerAssets(context: Context): StickerAssets =
        runCatching {
            val result =
                callViaBroadcast(context, ConfigContract.METHOD_STICKER_ASSETS, null, null)
                    ?: return StickerAssets(null, 0)
            if (!result.getBoolean(ConfigContract.KEY_OK)) return StickerAssets(null, 0)
            StickerAssets(
                result.getString(ConfigContract.KEY_VERSION)?.takeIf { it.isNotBlank() },
                result.getInt(ConfigContract.KEY_COUNT, 0),
            )
        }.getOrDefault(StickerAssets(null, 0))

    /**
     * 推一批贴纸缩略图（key = 图片对象名的 md5）。
     *
     * 分批而不是逐张：每批一个 Bundle，省掉几十次 binder 往返；单批控制在 ~200KB 以内，
     * 避免撞上 1MB 的 transaction 上限。
     */
    fun putStickerImages(
        context: Context,
        images: Map<String, ByteArray>,
    ): Boolean =
        runCatching {
            val bundle = Bundle()
            images.forEach { (key, bytes) -> bundle.putByteArray(key, bytes) }
            val extras =
                Bundle().apply {
                    putString(ConfigContract.KEY_OP, ConfigContract.OP_PUT)
                    putBundle(ConfigContract.KEY_IMAGES, bundle)
                }
            callViaBroadcast(context, ConfigContract.METHOD_STICKER_ASSETS, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /**
     * 提交这一版：把暂存目录并进正式目录、清掉旧图、写版本。
     *
     * [keys] 是这一版需要的全部 key；不在里面的旧图会在这一步删掉。
     */
    fun commitStickerAssets(
        context: Context,
        version: String,
        count: Int,
        keys: List<String>,
    ): Boolean =
        runCatching {
            val extras =
                Bundle().apply {
                    putString(ConfigContract.KEY_OP, ConfigContract.OP_COMMIT)
                    putString(ConfigContract.KEY_VERSION, version)
                    putInt(ConfigContract.KEY_COUNT, count)
                    putStringArrayList(ConfigContract.KEY_KEYS, ArrayList(keys))
                }
            callViaBroadcast(context, ConfigContract.METHOD_STICKER_ASSETS, null, extras)
                ?.getBoolean(ConfigContract.KEY_OK) == true
        }.getOrDefault(false)

    /** 贴纸目录同步元信息：moduleVersion / douyinVersion / at。 */
    fun stickerMeta(context: Context): org.json.JSONObject? =
        runCatching {
            val file = ConfigOps.profileDir(context, HostProfile.current(context), "sticker_meta.json")
            if (file.isFile) org.json.JSONObject(file.readText()) else null
        }.getOrNull()

}
