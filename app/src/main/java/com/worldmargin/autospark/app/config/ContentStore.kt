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

package com.worldmargin.autospark.app.config

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * 资源去重存储：内容相同的图只存一份，各档目录用软链接指向公共池。
 *
 * 国内版 / play 版的头像大量重复（同一个人的头像两版各拉一份）。公共池按**内容 md5**
 * 命名，真正字节只写一次；各档目录里的 `avatars/<uid>.png` 是 symlink 指向公共池。
 * 读取方（AvatarLoader）用 `File.readBytes()` 会自动跟随软链接，无需改动。
 *
 * 如果ROM不支持 symlink（写入失败），降级为各档各存一份真实文件——功能不受影响，
 * 只是没省到空间。
 */
object ContentStore {
    private const val POOL = "resource_public"

    /**
     * 把目录里去重前的旧真实文件转成 symlink（一次性迁移）。
     * 按内容 md5 收进公共池，原路径替换为软链接；已存在的链接跳过。
     */
    fun dedupeDir(
        context: Context,
        dir: File,
    ) {
        if (!dir.isDirectory) return
        val pool = File(context.cacheDir, POOL)
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || file.isSymbolicLink() || file.length() > 512 * 1024) return@forEach
            runCatching {
                val bytes = file.readBytes()
                val digest = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
                val real = File(pool, "$digest.img")
                if (!real.isFile) {
                    pool.mkdirs()
                    val temp = File(pool, "$digest.tmp")
                    temp.writeBytes(bytes)
                    if (!temp.renameTo(real)) { temp.delete(); return@forEach }
                }
                if (file.delete()) java.nio.file.Files.createSymbolicLink(file.toPath(), real.toPath())
            }
        }
    }

    private fun File.isSymbolicLink(): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(toPath()) }.getOrDefault(false)

    /** 写一张图：公共池存真实字节，目标路径建 symlink 指向它。返回是否成功。 */
    fun put(
        context: Context,
        target: File,
        bytes: ByteArray,
    ): Boolean {
        val digest = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
        val pool = File(context.cacheDir, POOL)
        val real = File(pool, "$digest.img")
        // 公共池按内容寻址：同名即同字节，不重复写
        if (!real.isFile) {
            pool.mkdirs()
            val temp = File(pool, "$digest.tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(real)) {
                temp.delete()
                return false
            }
        }
        target.parentFile?.mkdirs()
        // 先删旧目标（可能是上一版的真实文件或 symlink），再建链接
        if (target.exists() && !target.delete()) return false
        return runCatching { java.nio.file.Files.createSymbolicLink(target.toPath(), real.toPath()); true }
            .getOrDefault(false)
            // symlink 失败降级：直接存真实字节，功能不降级
            .let { linked ->
                if (linked) true
                else runCatching { target.writeBytes(bytes); true }.getOrDefault(false)
            }
    }
}
