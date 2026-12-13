package com.petgen.app

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.petgen.app.databinding.ActivityMainBinding
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var isRunning = false
    private var previewBitmap: android.graphics.Bitmap? = null
    // 当前预览图对应的 GIF 名，避免 onResume 反复解码同一张
    private var previewName: String? = null
    private lateinit var prefs: SharedPreferences

    companion object {
        const val PREFS_NAME = "pet_prefs"
        const val KEY_SIZE = "pet_size"
        const val KEY_BUBBLE_TEXTS = "bubble_texts"
        const val KEY_CLICK_SOUND = "click_sound_enabled"
        const val KEY_SOUND_TYPE = "sound_type"
        const val KEY_POS_X = "pet_pos_x"
        const val KEY_POS_Y = "pet_pos_y"
        const val DEFAULT_SIZE = 280
        private const val REQUEST_PICK_GIF = 1001
    }

    // 后台线程池随 Activity 生命周期关闭，避免静态线程池常驻
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(2)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        // Android 13+ 请求通知权限（前台服务需要）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2001)
            }
        }

        val savedSize = prefs.getInt(KEY_SIZE, DEFAULT_SIZE)
        // 防止存档越界（<80 或 >800）导致 setProgress 抛异常崩溃，夹取到合法范围
        val clampedSize = savedSize.coerceIn(80, 800)
        if (clampedSize != savedSize) {
            prefs.edit().putInt(KEY_SIZE, clampedSize).apply()
        }
        binding.sbSize.progress = clampedSize - 80
        binding.tvSizeValue.text = "${clampedSize}dp"

        val savedBubble = prefs.getString(KEY_BUBBLE_TEXTS, "")
        if (!savedBubble.isNullOrEmpty()) {
            binding.etBubbleTexts.setText(savedBubble)
        }

        binding.btnSaveBubble.setOnClickListener {
            val text = binding.etBubbleTexts.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, "请输入至少一句文案", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString(KEY_BUBBLE_TEXTS, text).apply()
            if (isRunning) {
                sendInternalBroadcast("com.petgen.app.UPDATE_BUBBLE")
            }
            Toast.makeText(this, "气泡文案已更新", Toast.LENGTH_SHORT).show()
        }

        // 音效设置
        binding.swClickSound.isChecked = prefs.getBoolean(KEY_CLICK_SOUND, false)
        val savedSoundType = prefs.getString(KEY_SOUND_TYPE, "duck")
        binding.rgSoundChoice.check(if (savedSoundType == "bingbing") binding.rbBingbing.id else binding.rbDuck.id)

        val saveSoundPref = {
            prefs.edit()
                .putBoolean(KEY_CLICK_SOUND, binding.swClickSound.isChecked)
                .putString(KEY_SOUND_TYPE, if (binding.rgSoundChoice.checkedRadioButtonId == binding.rbBingbing.id) "bingbing" else "duck")
                .apply()
            if (isRunning) {
                sendInternalBroadcast("com.petgen.app.UPDATE_SOUND")
            }
        }
        binding.swClickSound.setOnCheckedChangeListener { _, _ -> saveSoundPref() }
        binding.rgSoundChoice.setOnCheckedChangeListener { _, _ -> saveSoundPref() }

        // 上传 GIF
        binding.btnUploadGif.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "image/gif"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            try {
                startActivityForResult(intent, REQUEST_PICK_GIF)
            } catch (e: Exception) {
                // 降级：用 GET_CONTENT
                val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/gif"
                }
                try {
                    startActivityForResult(fallback, REQUEST_PICK_GIF)
                } catch (ex: Exception) {
                    Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnToggle.setOnClickListener {
            if (isRunning) stopPet() else startPet()
        }

        binding.sbSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val size = 80 + progress
                binding.tvSizeValue.text = "${size}dp"
                prefs.edit().putInt(KEY_SIZE, size).apply()
                if (isRunning) {
                    val intent = Intent("com.petgen.app.UPDATE_SIZE")
                    intent.putExtra("size", size)
                    sendBroadcast(intent.setPackage(packageName))
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        updateGifCount()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PICK_GIF && resultCode == Activity.RESULT_OK) {
            data?.data?.let { uri ->
                handleGifUpload(uri)
            }
        }
    }

    private fun handleGifUpload(uri: Uri) {
        // 读取用户选择的帧数
        val maxFrames = when (binding.rgFrameCount.checkedRadioButtonId) {
            binding.rb12.id -> 12
            binding.rb30.id -> 30
            else -> 15
        }
        Toast.makeText(this, "正在解析 GIF（${maxFrames}帧）...", Toast.LENGTH_SHORT).show()
        var outputDir: File? = null
        runInBackground {
            try {
                // 生成唯一名称（用时间戳）
                val gifName = "gif_${System.currentTimeMillis()}"
                outputDir = File(GifUtils.getGifRootDir(this), gifName)
                val frames = GifUtils.extractGifFrames(this, uri, outputDir!!, maxFrames = maxFrames, targetSize = 512)

                runOnUiThread {
                    // 上传期间 Activity 已被销毁（用户按返回）：此时不能再碰 binding，也没必要刷新计数
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (frames.isNotEmpty()) {
                        Toast.makeText(this, "上传成功！已提取 ${frames.size} 帧", Toast.LENGTH_SHORT).show()
                        updateGifCount()
                        // 如果桌宠正在运行，通知刷新素材
                        if (isRunning) {
                            sendInternalBroadcast("com.petgen.app.REFRESH_GIFS")
                        }
                    } else {
                        Toast.makeText(this, "解析失败，请确认是 GIF 格式", Toast.LENGTH_SHORT).show()
                        outputDir?.deleteRecursively()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                // 异常中断时清理半成品目录与损坏帧，避免残留磁盘垃圾
                outputDir?.deleteRecursively()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, "解析出错：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * 应用内广播统一出口：Service 侧的四个接收器都用 RECEIVER_NOT_EXPORTED 注册，
     * 裸 Intent(action) 是隐式广播，靠"同应用"这一隐式条件才能命中，Android 后续版本
     * 会拒绝投递甚至抛异常（Lint: UnsafeImplicitIntentLaunch）。显式限定包名后既不会再被
     * 拆成隐式广播，也不会被外部应用看到。
     */
    private fun sendInternalBroadcast(action: String) {
        try {
            sendBroadcast(Intent(action).setPackage(packageName))
        } catch (_: Exception) {}
    }

    /**
     * 统一的后台提交入口：Activity 销毁后 ioExecutor 已 shutdown，
     * 此时再 execute 会抛 RejectedExecutionException 并崩在调用线程（通常是主线程），必须吞掉
     */
    private fun runInBackground(task: () -> Unit) {
        try {
            ioExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            // 已销毁，任务无需再执行
        }
    }

    private fun updateGifCount() {
        runInBackground {
            val list = GifUtils.getGifList(this)
            val count = list.size
            // 顺手刷新预览图：之前 ivPetPreview 从头到尾没赋过图，顶部白占 176dp 一块空白。
            // 取列表末尾（名字是时间戳，排序后最新的在最后），刚上传完能立刻看到效果；
            // onResume 每次回到前台都会调到这里，GIF 没变就不重复解码。
            val name = list.lastOrNull()
            val needPreview = name != previewName
            val preview = if (needPreview) name?.let { GifUtils.loadGifPreview(this, it) } else null
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    if (needPreview) preview?.recycle()
                    return@runOnUiThread
                }
                binding.tvGifCount.text = "已上传 $count 个 GIF"
                if (needPreview) {
                    val old = previewBitmap
                    previewBitmap = preview
                    previewName = name
                    binding.ivPetPreview.setImageBitmap(preview)
                    // 换图后再回收旧预览，避免 View 正在绘制它
                    if (old != null && old !== preview) old.recycle()
                }
                // 没有素材时把预览收起来，别在顶部白留一块空白
                binding.ivPetPreview.visibility = if (previewBitmap == null) View.GONE else View.VISIBLE
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdown()
        previewBitmap?.let { try { it.recycle() } catch (_: Exception) {} }
        previewBitmap = null
    }

    override fun onResume() {
        super.onResume()
        isRunning = PetFloatingService.isRunning
        updateUI()
        updateGifCount()
    }

    private fun startPet() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.need_overlay_permission, Toast.LENGTH_SHORT).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        val intent = Intent(this, PetFloatingService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isRunning = true
        updateUI()
        Toast.makeText(this, R.string.pet_running, Toast.LENGTH_SHORT).show()
    }

    private fun stopPet() {
        stopService(Intent(this, PetFloatingService::class.java))
        isRunning = false
        updateUI()
        Toast.makeText(this, R.string.pet_stopped, Toast.LENGTH_SHORT).show()
    }

    private fun updateUI() {
        if (isRunning) {
            binding.btnToggle.text = getString(R.string.stop_pet)
            binding.tvStatus.text = getString(R.string.pet_running)
        } else {
            binding.btnToggle.text = getString(R.string.start_pet)
            binding.tvStatus.text = getString(R.string.pet_stopped)
        }
    }
}
