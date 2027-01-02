package com.petgen.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 宠物包导出/导入：把「GIF 帧 + 外观设置」打成一个 zip，换机或分享给朋友用。
 *
 * 包结构：
 *   manifest.json
 *   gifs/<gif 名>/frame_<n>.png
 *
 * 导入只接受白名单内的路径（防止 zip slip），并限制总大小/条目数/单帧大小（防 zip 炸弹）。
 */
object PetPackUtils {
    const val FORMAT_VERSION = 1
    private const val MANIFEST_NAME = "manifest.json"
    private const val MAX_TOTAL_BYTES = 300L * 1024 * 1024
    // 与 MAX_GIFS × MAX_FRAMES_PER_GIF 对齐：200 个 GIF 各 30 帧 + manifest + 每个 GIF 一个目录条目，
    // 最多 200×30 + 1 + 200 = 6201 条。原来 6000 会让 App 自己导出的满配包（6001 条）导不回来
    private const val MAX_ENTRIES = 6400
    private const val MAX_MANIFEST_BYTES = 256L * 1024
    private const val MAX_FRAME_BYTES = 8L * 1024 * 1024
    private const val MAX_GIFS = 200
    // 与 App 上传界面的最大帧数选项、GifUtils.MAX_PLAYBACK_FRAMES 保持一致：播放时会把整批帧解成 512×512 ARGB_8888
    // 位图常驻内存（每帧约 1MB），原来放到 120 帧约 120MB，第三方/被改过的包导入后会直接把进程 OOM
    private const val MAX_FRAMES_PER_GIF = 30
    // 帧的像素尺寸上限（宽、高各自）：App 自己提取的帧是 512×512，这里给 2 倍余量。
    // 只限字节数挡不住「体积小、尺寸大」的 PNG（如纯色 20000×20000 不到 8MB），
    // 导入后在播放时全尺寸解码会 OOM，必须在导入/导出时按文件头尺寸拒绝
    private const val MAX_FRAME_DIM = 1024
    private val GIF_NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val FRAME_NAME_REGEX = Regex("^frame_\\d+\\.png$")

    data class ImportResult(val gifCount: Int)

    /** 导出/播放统一使用的帧列表：旧版本导入的超长 GIF 只取前 30 帧 */
    private fun effectiveFrames(context: Context, name: String): List<File> =
        GifUtils.getFrameFiles(context, name).take(MAX_FRAMES_PER_GIF)

    /**
     * 把当前所有 GIF 和设置写成 zip。
     * @return 导出的 GIF 个数（0 表示当前没有素材）
     */
    fun exportPack(context: Context, out: OutputStream, prefs: SharedPreferences): Int {
        val gifNames = GifUtils.getGifList(context)
        val exportedNames = gifNames.filter { GifUtils.getFrameFiles(context, it).isNotEmpty() }
        // 导出前按导入侧同一组上限预检：以前导出不设限，重库导出的包换机后导入才报
        // 「宠物包太大 / 条目太多 / GIF 太多」，用户拿到的是一个导不回去的包
        checkExportable(context, exportedNames)

        val manifest = JSONObject().apply {
            put("format", FORMAT_VERSION)
            put("app", "pet-generator")
            put("exportedAt", System.currentTimeMillis())
            put("size", prefs.getInt(MainActivity.KEY_SIZE, MainActivity.DEFAULT_SIZE))
            put("clickSound", prefs.getBoolean(MainActivity.KEY_CLICK_SOUND, false))
            put("soundType", prefs.getString(MainActivity.KEY_SOUND_TYPE, "duck") ?: "duck")
            val bubbleRaw = prefs.getString(MainActivity.KEY_BUBBLE_TEXTS, "") ?: ""
            val bubbleList = bubbleRaw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            put("bubbleTexts", JSONArray().apply { bubbleList.forEach { put(it) } })
            put("gifs", JSONArray().apply {
                exportedNames.forEach { name ->
                    put(JSONObject().apply {
                        put("name", name)
                        put("frames", effectiveFrames(context, name).size)
                    })
                }
            })
        }

        val manifestBytes = manifest.toString().toByteArray(Charsets.UTF_8)
        if (manifestBytes.size.toLong() > MAX_MANIFEST_BYTES) {
            throw IllegalArgumentException("气泡文案太长，manifest 超过 ${MAX_MANIFEST_BYTES / 1024}KB 上限，导出的包无法再导入")
        }
        // manifest 也算在导入侧的总字节上限里
        val totalBytes = exportedNames.sumOf { name ->
            effectiveFrames(context, name).sumOf { it.length() }
        } + manifestBytes.size
        if (totalBytes > MAX_TOTAL_BYTES) {
            throw IllegalArgumentException(
                "宠物包超过 ${MAX_TOTAL_BYTES / (1024 * 1024)}MB 上限（约 ${totalBytes / (1024 * 1024)}MB），导出的包无法再导入"
            )
        }

        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_NAME))
            zip.write(manifestBytes)
            zip.closeEntry()
            for (name in exportedNames) {
                for (frame in effectiveFrames(context, name)) {
                    zip.putNextEntry(ZipEntry("gifs/$name/${frame.name}"))
                    frame.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        return exportedNames.size
    }

    /** 导出前的预检：保证导出的包能被本 App 的导入校验接受，不会「导出成功、换机导不回来」 */
    private fun checkExportable(context: Context, exportedNames: List<String>) {
        if (exportedNames.size > MAX_GIFS) {
            throw IllegalArgumentException("GIF 太多（最多 $MAX_GIFS 个），导出的包无法再导入")
        }
        var frameCount = 0
        for (name in exportedNames) {
            if (!GIF_NAME_REGEX.matches(name)) {
                throw IllegalArgumentException("GIF 名称不合法，无法导出：$name")
            }
            // 旧数据可能超过 30 帧：导出只带前 30 帧（和播放加载的上限一致），
            // 不再直接拒绝，否则老用户整个宠物包都导不出去
            val frames = effectiveFrames(context, name)
            frameCount += frames.size
            // 导出不写目录条目，条目数 = manifest + 各帧
            if (frameCount + 1 > MAX_ENTRIES) {
                throw IllegalArgumentException("宠物包条目太多（超过 $MAX_ENTRIES 条），导出的包无法再导入")
            }
            for (frame in frames) {
                if (frame.length() > MAX_FRAME_BYTES) {
                    throw IllegalArgumentException(
                        "单帧文件太大（${frame.length() / (1024 * 1024)}MB，上限 ${MAX_FRAME_BYTES / (1024 * 1024)}MB）：$name/${frame.name}"
                    )
                }
                requireFrameSizeOk(frame, "$name/${frame.name}")
            }
        }
    }

    /** 只读 PNG 文件头校验像素尺寸：单帧字节数不超标不代表解码后内存不超标 */
    private fun requireFrameSizeOk(frame: File, label: String) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(frame.absolutePath, bounds)
        if (bounds.outWidth > MAX_FRAME_DIM || bounds.outHeight > MAX_FRAME_DIM) {
            throw IllegalArgumentException(
                "帧尺寸过大（${bounds.outWidth}×${bounds.outHeight}，上限 ${MAX_FRAME_DIM}px）：$label"
            )
        }
    }

    /**
     * 从 zip 导入：先完整解到 cache 里的临时目录并校验，再逐个合并进 pet_gifs（同名覆盖），
     * 同时应用包里的气泡/音效/大小设置。任何校验失败都不会改动现有数据。
     */
    fun importPack(context: Context, input: InputStream, prefs: SharedPreferences): ImportResult {
        val staging = File(context.cacheDir, "pet_pack_import")
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw IllegalArgumentException("无法创建临时目录")

        try {
            var totalBytes = 0L
            var entryCount = 0
            var manifestText: String? = null
            val importedDirs = LinkedHashMap<String, File>()

            ZipInputStream(input).use { zip ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    // 目录条目也要计入总数：否则一个塞满海量空目录的 zip 可以绕过条目上限空转主循环
                    entryCount++
                    if (entryCount > MAX_ENTRIES) throw IllegalArgumentException("宠物包条目太多")
                    if (entry.isDirectory) continue

                    // 统一成正斜杠，并拒绝绝对路径 / 含 .. 的路径（zip slip）
                    val name = entry.name.replace('\\', '/')
                    if (name.startsWith("/") || name.split('/').any { it == ".." }) {
                        throw IllegalArgumentException("宠物包路径不安全")
                    }

                    when {
                        name == MANIFEST_NAME -> {
                            val out = ByteArrayOutputStream()
                            var read = 0L
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                read += n
                                totalBytes += n
                                if (read > MAX_MANIFEST_BYTES) throw IllegalArgumentException("manifest 太大")
                                if (totalBytes > MAX_TOTAL_BYTES) throw IllegalArgumentException("宠物包太大")
                                out.write(buffer, 0, n)
                            }
                            manifestText = String(out.toByteArray(), Charsets.UTF_8)
                        }
                        name.startsWith("gifs/") -> {
                            val parts = name.split('/')
                            val gifName = if (parts.size == 3) parts[1] else null
                            val frameName = if (parts.size == 3) parts[2] else null
                            if (gifName != null && frameName != null &&
                                GIF_NAME_REGEX.matches(gifName) && FRAME_NAME_REGEX.matches(frameName)) {
                                if (!importedDirs.containsKey(gifName) && importedDirs.size >= MAX_GIFS) {
                                    throw IllegalArgumentException("宠物包 GIF 太多")
                                }
                                val dir = File(staging, "gifs/$gifName")
                                if (!dir.exists() && !dir.mkdirs()) throw IllegalArgumentException("无法写入临时文件")
                                val outFile = File(dir, frameName)
                                var fileBytes = 0L
                                FileOutputStream(outFile).use { out ->
                                    while (true) {
                                        val n = zip.read(buffer)
                                        if (n < 0) break
                                        fileBytes += n
                                        totalBytes += n
                                        if (fileBytes > MAX_FRAME_BYTES) throw IllegalArgumentException("单帧文件太大")
                                        if (totalBytes > MAX_TOTAL_BYTES) throw IllegalArgumentException("宠物包太大")
                                        out.write(buffer, 0, n)
                                    }
                                }
                                if (fileBytes > 0) {
                                    importedDirs[gifName] = dir
                                } else {
                                    outFile.delete()
                                }
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }

            if (manifestText == null) throw IllegalArgumentException("不是宠物包（缺少 manifest.json）")
            val manifest = try {
                JSONObject(manifestText!!)
            } catch (_: Exception) {
                throw IllegalArgumentException("宠物包 manifest 损坏")
            }
            if (manifest.optInt("format", 0) != FORMAT_VERSION) {
                throw IllegalArgumentException("宠物包版本不兼容")
            }

            // 逐帧校验像素尺寸：单帧 ≤8MB 挡不住「体积小、尺寸大」的 PNG，
            // 这种帧导入后会在播放解码时 OOM，必须在这里拒绝整个包
            for ((name, dir) in importedDirs) {
                dir.listFiles { _, n -> FRAME_NAME_REGEX.matches(n) }?.forEach { frame ->
                    requireFrameSizeOk(frame, "$name/${frame.name}")
                }
            }

            val validDirs = LinkedHashMap<String, File>()
            for ((name, dir) in importedDirs) {
                val frames = dir.listFiles { _, n -> FRAME_NAME_REGEX.matches(n) } ?: emptyArray()
                if (frames.isEmpty()) continue
                // 以前这里会把超过 30 帧的 GIF 静默过滤掉；包里只要还有别的 GIF 就显示导入成功，
                // 用户根本不知道少了一个。改成明确报错
                if (frames.size > MAX_FRAMES_PER_GIF) {
                    throw IllegalArgumentException(
                        "GIF「$name」有 ${frames.size} 帧，超过 $MAX_FRAMES_PER_GIF 帧上限，无法导入"
                    )
                }
                validDirs[name] = dir
            }
            if (validDirs.isEmpty()) throw IllegalArgumentException("宠物包里没有可用的 GIF")

            // 全部校验通过后才动真正的数据目录
            val root = GifUtils.getGifRootDir(context)
            for ((name, srcDir) in validDirs) {
                val target = File(root, name)
                if (target.exists()) target.deleteRecursively()
                if (!srcDir.renameTo(target)) {
                    // rename 跨文件系统失败时退回拷贝
                    target.mkdirs()
                    srcDir.listFiles { _, n -> FRAME_NAME_REGEX.matches(n) }?.forEach { f ->
                        try { f.copyTo(File(target, f.name), overwrite = true) } catch (_: Exception) {}
                    }
                }
            }

            // 应用外观设置（缺省字段保持原值）
            val edit = prefs.edit()
            val size = manifest.optInt("size", -1)
            if (size in 80..800) edit.putInt(MainActivity.KEY_SIZE, size)
            if (manifest.has("clickSound")) edit.putBoolean(MainActivity.KEY_CLICK_SOUND, manifest.optBoolean("clickSound", false))
            val soundType = manifest.optString("soundType", "")
            if (soundType == "duck" || soundType == "bingbing") edit.putString(MainActivity.KEY_SOUND_TYPE, soundType)
            val bubbles = manifest.optJSONArray("bubbleTexts")
            if (bubbles != null) {
                val list = mutableListOf<String>()
                for (i in 0 until bubbles.length()) {
                    val t = bubbles.optString(i, "").trim()
                    if (t.isNotEmpty()) list.add(t)
                }
                // 包里的气泡文案是“默认”时（空数组）要清掉本机旧的自定义文案
                if (list.isNotEmpty()) {
                    edit.putString(MainActivity.KEY_BUBBLE_TEXTS, list.joinToString("\n"))
                } else {
                    edit.remove(MainActivity.KEY_BUBBLE_TEXTS)
                }
            }
            edit.apply()

            return ImportResult(validDirs.size)
        } finally {
            staging.deleteRecursively()
        }
    }
}
