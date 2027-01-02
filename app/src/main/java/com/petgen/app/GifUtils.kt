package com.petgen.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Movie
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

object GifUtils {

    // 帧文件名格式：frame_1.png、frame_2.png……
    private val FRAME_FILE_REGEX = Regex("^frame_(\\d+)\\.png$")

    // 播放/导出时单个 GIF 最多加载的帧数，与上传界面最大帧数和宠物包导入上限一致
    const val MAX_PLAYBACK_FRAMES = 30

    /**
     * 从 Uri 解析 GIF，提取最多 maxFrames 帧，保存到目标目录
     * @return 保存的帧文件列表
     */
    fun extractGifFrames(
        context: Context,
        gifUri: Uri,
        outputDir: File,
        maxFrames: Int = 15,
        targetSize: Int = 512,
        startFraction: Float = 0f,
        endFraction: Float = 1f
    ): List<File> {
        if (!outputDir.exists()) outputDir.mkdirs()

        val inputStream = context.contentResolver.openInputStream(gifUri) ?: return emptyList()
        val movie: Movie?
        try {
            movie = Movie.decodeStream(inputStream)
        } finally {
            try { inputStream.close() } catch (_: Exception) {}
        }

        if (movie == null) return emptyList()

        val width = movie.width()
        val height = movie.height()
        if (width <= 0 || height <= 0) return emptyList()

        val totalFrames = estimateFrameCount(movie)
        // 裁剪：只取 [startFraction, endFraction] 这一段里的帧（按帧序近似，和原来的
        //「总帧数/时长」映射一致）。end 必须 > start，否则退化成只取一帧
        var safeStart = startFraction.coerceIn(0f, 1f)
        var safeEnd = endFraction.coerceIn(0f, 1f)
        if (safeEnd < safeStart) safeEnd = safeStart
        val startIdx = (safeStart * totalFrames).toInt().coerceIn(0, totalFrames - 1)
        val endIdx = kotlin.math.ceil((safeEnd * totalFrames).toDouble()).toInt()
            .coerceIn(startIdx + 1, totalFrames)
        val rangeCount = endIdx - startIdx
        val frameIndices = when {
            rangeCount <= maxFrames -> (startIdx until endIdx).toList()
            maxFrames <= 1 -> listOf(startIdx)
            else -> (0 until maxFrames)
                .map { i -> startIdx + i * (rangeCount - 1) / (maxFrames - 1) }
                .distinct()
        }

        val savedFiles = mutableListOf<File>()

        // 创建透明背景的 Bitmap（限制工作尺寸，防止超大 GIF 直接 OOM）
        val workScale = minOf(1f, 1024f / maxOf(width, height))
        val workW = (width * workScale).toInt().coerceAtLeast(1)
        val workH = (height * workScale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(workW, workH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 任何一帧在缩放/压缩阶段抛异常，都必须回收工作位图，否则整批帧的内存全部泄漏
        try {
            for ((index, frameIdx) in frameIndices.withIndex()) {
                // 计算该帧的时间点
                val timeMs = if (totalFrames > 1) {
                    (frameIdx * movie.duration() / totalFrames).coerceAtMost((movie.duration() - 1).coerceAtLeast(0))
                } else 0

                canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
                movie.setTime(timeMs)
                canvas.save()
                canvas.scale(workScale, workScale)
                movie.draw(canvas, 0f, 0f)
                canvas.restore()

                // 缩放到目标尺寸，保持比例
                val scaled = if (workW != targetSize || workH != targetSize) {
                    val scale = minOf(targetSize.toFloat() / workW, targetSize.toFloat() / workH)
                    val sw = (workW * scale).toInt().coerceAtLeast(1)
                    val sh = (workH * scale).toInt().coerceAtLeast(1)
                    val result = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
                    val c = Canvas(result)
                    // 目标尺寸与源位图完全相同时 createScaledBitmap 会**原样返回源位图本身**，
                    // 随后 tmp.recycle() 就把共用的工作位图回收了：下一帧 canvas.drawColor 直接抛
                    // "Canvas: trying to use a recycled bitmap"，整张 512×N 的 GIF 上传必失败。
                    // 这种情况改为拷贝一份，兜底再判一次引用，绝不回收工作位图本身。
                    val tmp = if (sw == workW && sh == workH) {
                        bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        Bitmap.createScaledBitmap(bitmap, sw, sh, true)
                    }
                    c.drawBitmap(tmp, ((targetSize - sw) / 2).toFloat(), ((targetSize - sh) / 2).toFloat(), null)
                    if (tmp !== bitmap) try { tmp.recycle() } catch (_: Exception) {}
                    result
                } else bitmap.copy(Bitmap.Config.ARGB_8888, false)

                val outFile = File(outputDir, "frame_${index + 1}.png")
                var compressed = false
                // 压缩失败（磁盘满/IO 异常）时也要回收本帧，不能让 scaled 悬空
                try {
                    FileOutputStream(outFile).use { out ->
                        compressed = scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                } finally {
                    if (scaled != bitmap) scaled.recycle()
                }
                // compress 返回 false 时文件是残缺的，不能计入成功帧，否则播放到一半会突然断帧
                if (compressed) savedFiles.add(outFile) else outFile.delete()
            }
        } finally {
            bitmap.recycle()
        }

        return savedFiles
    }

    data class GifInfo(val durationMs: Int, val width: Int, val height: Int)

    /** 读 GIF 时长/尺寸，给上传前的裁剪对话框用；失败返回 null */
    fun readGifInfo(context: Context, gifUri: Uri): GifInfo? {
        val inputStream = try {
            context.contentResolver.openInputStream(gifUri)
        } catch (_: Exception) {
            null
        } ?: return null
        val movie = try {
            Movie.decodeStream(inputStream)
        } catch (_: Throwable) {
            null
        } finally {
            try { inputStream.close() } catch (_: Exception) {}
        }
        if (movie == null) return null
        return GifInfo(movie.duration(), movie.width(), movie.height())
    }

    /**
     * 估算 GIF 帧数（通过遍历时间点检测画面变化）
     */
    private fun estimateFrameCount(movie: Movie): Int {
        val duration = movie.duration()
        if (duration <= 0) return 1

        // 限制采样 bitmap 尺寸，防止超大 GIF 直接 OOM
        val width = movie.width()
        val height = movie.height()
        val workScale = minOf(1f, 512f / maxOf(width, height))
        val w = (width * workScale).toInt().coerceAtLeast(1)
        val h = (height * workScale).toInt().coerceAtLeast(1)
        var frameCount = 0
        var t = 0
        val step = 20 // 20ms 步长，更密采样减少漏帧
        var iterations = 0
        val maxIterations = 800 // 最多采样 16 秒，防止超长 GIF 导致帧估计卡死

        // 两张采样位图改为嵌套 try/finally：原来两张都在 try 之前一次性创建，
        // 第二张创建时若 OOM（大尺寸 GIF 常见），第一张已经分配却永远不会被回收
        val bmp1 = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val bmp2 = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val c1 = Canvas(bmp1)
                val c2 = Canvas(bmp2)
                while (t < duration && iterations < maxIterations) {
                    c2.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
                    movie.setTime(t)
                    c2.save()
                    c2.scale(workScale, workScale)
                    movie.draw(c2, 0f, 0f)
                    c2.restore()

                    if (t == 0 || !bitmapsEqual(bmp1, bmp2)) {
                        frameCount++
                        // 复制 bmp2 到 bmp1
                        c1.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
                        c1.drawBitmap(bmp2, 0f, 0f, null)
                    }
                    t += step
                    iterations++
                }
            } finally {
                // 采样过程抛异常也要回收第二张采样位图
                bmp2.recycle()
            }
        } finally {
            bmp1.recycle()
        }

        // 至少 1 帧，最多 60 帧
        return frameCount.coerceIn(1, 60)
    }

    private fun bitmapsEqual(b1: Bitmap, b2: Bitmap): Boolean {
        if (b1.width != b2.width || b1.height != b2.height) return false
        // 采样比较（每 2 个像素比一个，减少局部动画漏检）
        for (y in 0 until b1.height step 2) {
            for (x in 0 until b1.width step 2) {
                if (b1.getPixel(x, y) != b2.getPixel(x, y)) return false
            }
        }
        return true
    }

    /**
     * 获取用户上传的 GIF 存储根目录
     */
    fun getGifRootDir(context: Context): File {
        return File(context.filesDir, "pet_gifs").apply { mkdirs() }
    }

    /**
     * 获取所有已上传的 GIF 名称列表（目录名）
     */
    fun getGifList(context: Context): List<String> {
        val root = getGifRootDir(context)
        return root.listFiles { f -> f.isDirectory && f.listFiles { _, n -> n.startsWith("frame_") }?.isNotEmpty() == true }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
    }

    /**
     * 加载某个 GIF 的所有帧为 Bitmap（缩放到 512x512 节省内存）
     */
    fun loadGifFrames(
        context: Context,
        gifName: String,
        targetSize: Int = 512,
        maxFrames: Int = MAX_PLAYBACK_FRAMES
    ): List<Bitmap> {
        val frames = mutableListOf<Bitmap>()
        // 按帧号排序读取：之前是 frame_1、frame_2… 顺序探测，一旦中间某帧缺失（压缩失败被删除、
        // 或者文件被外部清理）就在缺口处 break，后面完好的帧永远播不到，动画凭空少一截
        // 旧版本（v2.7.0）可能导入过最多 120 帧的 GIF；这里统一只加载前 30 帧，
        // 否则升级后旧数据仍会整批解码，120 张 512×512 位图约 120MB，可能 OOM
        val frameFiles = getFrameFiles(context, gifName).take(maxFrames.coerceAtLeast(1))
        for (file in frameFiles) {
            try {
                // 先读尺寸再按 inSampleSize 解码：帧文件可能来自导入的宠物包，单帧 ≤8MB 并不代表
                // 像素尺寸小（纯色大图 PNG 压缩后很小），直接全尺寸解码会 OOM；采样后最长边 < 2×targetSize
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) continue
                val opts = android.graphics.BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetSize)
                }
                val bmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
                if (bmp != null) {
                    val scaled = scaleToSquare(bmp, targetSize)
                    if (scaled != null) frames.add(scaled)
                }
            } catch (_: Throwable) {
                // 单帧解码失败（含 OOM）不能拖垮整批或崩掉线程池线程，跳过这一帧继续
            }
        }
        return frames
    }

    /**
     * 解码采样率：让解码后的最长边小于 2×targetSize，避免超大图全尺寸解码 OOM，
     * 同时保留足够像素给 scaleToSquare。按最长边算，极端长条图（如 20000×100）也不会全尺寸解码。
     */
    private fun sampleSizeFor(width: Int, height: Int, targetSize: Int): Int {
        val maxDim = maxOf(width, height)
        var sample = 1
        while (maxDim / (sample * 2) >= targetSize) {
            sample *= 2
        }
        return sample
    }

    /**
     * 把位图等比缩放到 targetSize 正方形中（居中留白）。
     * 源位图只作中转，成功或失败都必须在 finally 里回收，否则缩放抛 OOM 时整批加载全部漏内存。
     * @return 新位图；失败返回 null
     */
    private fun scaleToSquare(bmp: Bitmap, targetSize: Int): Bitmap? {
        if (bmp.width == targetSize && bmp.height == targetSize) return bmp
        var result: Bitmap? = null
        var tmp: Bitmap? = null
        try {
            val scale = minOf(targetSize.toFloat() / bmp.width, targetSize.toFloat() / bmp.height)
            val sw = (bmp.width * scale).toInt().coerceAtLeast(1)
            val sh = (bmp.height * scale).toInt().coerceAtLeast(1)
            result = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
            val c = Canvas(result)
            tmp = Bitmap.createScaledBitmap(bmp, sw, sh, true)
            c.drawBitmap(tmp, ((targetSize - sw) / 2).toFloat(), ((targetSize - sh) / 2).toFloat(), null)
            return result
        } catch (_: Throwable) {
            try { result?.recycle() } catch (_: Exception) {}
            return null
        } finally {
            try { tmp?.recycle() } catch (_: Exception) {}
            try { bmp.recycle() } catch (_: Exception) {}
        }
    }

    /**
     * 只读某个 GIF 的第一帧，供主界面预览用（不整批加载，避免为了显示一张图把 30 帧全解出来）。
     * 按目标尺寸做 inSampleSize 下采样，失败返回 null。
     */
    fun loadGifPreview(context: Context, gifName: String, targetPx: Int = 320): Bitmap? {
        val dir = File(getGifRootDir(context), gifName)
        // 取帧号最小的那一帧，而不是 frame_1（中间帧缺失时 frame_1 可能不存在）
        val first = dir.listFiles { _, n -> FRAME_FILE_REGEX.matches(n) }
            ?.minByOrNull { FRAME_FILE_REGEX.find(it.name)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }
            ?: return null
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(first.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = android.graphics.BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                // 按最长边采样：极端长条图（如 20000×100）按短边判断会把最长边全尺寸解码
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetPx)
            }
            android.graphics.BitmapFactory.decodeFile(first.absolutePath, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /** 某个 GIF 的帧文件，按帧号排序（frame_1、frame_2…）；目录不存在返回空 */
    fun getFrameFiles(context: Context, gifName: String): List<File> {
        val dir = File(getGifRootDir(context), gifName)
        return dir.listFiles { _, n -> FRAME_FILE_REGEX.matches(n) }
            ?.sortedBy { FRAME_FILE_REGEX.find(it.name)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }
            ?: emptyList()
    }

    /**
     * 删除某个 GIF
     */
    fun deleteGif(context: Context, gifName: String): Boolean {
        val dir = File(getGifRootDir(context), gifName)
        return dir.deleteRecursively()
    }
}
