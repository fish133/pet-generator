package com.petgen.app

import android.content.Context
import android.content.SharedPreferences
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
    private const val MAX_ENTRIES = 6000
    private const val MAX_MANIFEST_BYTES = 256L * 1024
    private const val MAX_FRAME_BYTES = 8L * 1024 * 1024
    private const val MAX_GIFS = 200
    // 与 App 上传界面的最大帧数选项（30 帧）保持一致：播放时会把整批帧解成 512×512 ARGB_8888
    // 位图常驻内存（每帧约 1MB），原来放到 120 帧约 120MB，第三方/被改过的包导入后会直接把进程 OOM
    private const val MAX_FRAMES_PER_GIF = 30
    private val GIF_NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val FRAME_NAME_REGEX = Regex("^frame_\\d+\\.png$")

    data class ImportResult(val gifCount: Int)

    /**
     * 把当前所有 GIF 和设置写成 zip。
     * @return 导出的 GIF 个数（0 表示当前没有素材）
     */
    fun exportPack(context: Context, out: OutputStream, prefs: SharedPreferences): Int {
        val gifNames = GifUtils.getGifList(context)
        val exportedNames = gifNames.filter { GifUtils.getFrameFiles(context, it).isNotEmpty() }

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
                        put("frames", GifUtils.getFrameFiles(context, name).size)
                    })
                }
            })
        }

        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_NAME))
            zip.write(manifest.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            for (name in exportedNames) {
                for (frame in GifUtils.getFrameFiles(context, name)) {
                    zip.putNextEntry(ZipEntry("gifs/$name/${frame.name}"))
                    frame.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
        return exportedNames.size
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

            val validDirs = importedDirs.filterValues { dir ->
                val frames = dir.listFiles { _, n -> FRAME_NAME_REGEX.matches(n) } ?: emptyArray()
                frames.isNotEmpty() && frames.size <= MAX_FRAMES_PER_GIF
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
