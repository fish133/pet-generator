package com.petgen.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.media.SoundPool
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class PetFloatingService : Service() {

    companion object {
        @Volatile
        var isRunning = false
        private const val CHANNEL_ID = "pet_service_channel"
        private const val NOTIFICATION_ID = 1001
    }

    // 后台线程池随 Service 生命周期关闭，避免静态线程池常驻
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(2)

    /**
     * 统一的后台提交入口：onDestroy 已 shutdown 线程池后再 execute 会抛 RejectedExecutionException。
     * 广播回调、菜单点击里抛在主线程序列，会直接崩进程，必须吞掉并报告"没提交成功"。
     * @return true 已入队；false 线程池已关闭，任务不会执行
     */
    private fun postInBackground(task: () -> Unit): Boolean {
        return try {
            ioExecutor.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var petView: View
    private lateinit var ivPet: ImageView
    private lateinit var tvBubble: TextView
    private var layoutParams: WindowManager.LayoutParams? = null
    private var menuView: View? = null
    private lateinit var prefs: SharedPreferences
    // 单位是 dp（与主界面滑块、存档一致）；写进 WindowManager.LayoutParams 前必须换算成 px
    private var petSize = 280

    /** dp → px：WindowManager.LayoutParams 的宽高是像素，直接把 dp 当 px 用会让桌宠偏小 density 倍 */
    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    // 音效
    private var soundPool: SoundPool? = null
    private var duckSoundId = 0
    private var bingbingSoundId = 0
    private var clickSoundEnabled = false
    private var soundType = "duck"

    private fun loadSoundSettings() {
        try {
            if (!::prefs.isInitialized) return
            clickSoundEnabled = prefs.getBoolean(MainActivity.KEY_CLICK_SOUND, false)
            soundType = prefs.getString(MainActivity.KEY_SOUND_TYPE, "duck") ?: "duck"
        } catch (_: Exception) {}
    }

    private fun playClickSound() {
        if (!clickSoundEnabled) return
        val sp = soundPool ?: return
        val soundId = if (soundType == "bingbing") bingbingSoundId else duckSoundId
        if (soundId != 0) sp.play(soundId, 1f, 1f, 1, 0, 1f)
    }

    // 默认气泡文案（用户未自定义时使用，留空则不显示）
    private val defaultBubbleTexts = listOf("你好呀", "今天也要加油哦", "摸摸~")
    private var bubbleTexts: List<String> = defaultBubbleTexts

    private fun loadBubbleTexts() {
        try {
            if (!::prefs.isInitialized) return
            val saved = prefs.getString(MainActivity.KEY_BUBBLE_TEXTS, "")
            if (!saved.isNullOrEmpty()) {
                val list = saved.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                if (list.isNotEmpty()) { bubbleTexts = list; return }
            }
            bubbleTexts = defaultBubbleTexts
        } catch (e: Exception) { bubbleTexts = defaultBubbleTexts }
    }

    // ===== GIF 素材管理（按需加载，避免 OOM）=====
    // 素材列表与当前索引会被主线程（动画/菜单）和后台线程（目录扫描/切换）同时读写，
    // 加 @Volatile 保证跨线程看到最新值，避免拿到过期的列表快照而按下标越界
    @Volatile private var gifNames: List<String> = emptyList()   // 所有 GIF 名称
    // 后台线程整批替换、主线程动画每 80ms 读取，加 @Volatile 保证主线程能看到最新批次
    @Volatile private var currentFrames: List<Bitmap> = emptyList()   // 当前正在播放的帧
    @Volatile private var currentFramesIndex = -1            // currentFrames 属于哪个 GIF 索引
    @Volatile private var currentGifIndex = 0                // 当前 idle 用的 GIF 索引
    private var isPlayingCustom = false                       // 是否正在播放点击触发的 GIF
    private var customFrames: List<Bitmap> = emptyList()     // 点击触发播放的帧
    // 已被替换、等待 500ms 延迟回收的旧帧批次（防销毁时漏回收导致 Bitmap 泄漏）
    private val pendingOldFrames = mutableListOf<List<Bitmap>>()
    // 已在后台加载、待提交到主线程的自定义帧批次（防 Service 销毁时回调被移除导致 Bitmap 泄漏）
    private val pendingSubmitCustomFrames = mutableListOf<List<Bitmap>>()
    // 待机帧“单飞”守卫：动画每 80ms 取一次空闲帧，currentFrames 为空时若不加锁会重复提交整批解码
    // （启动瞬间可并发解码 5~10 批、每批最多 30 张 512x512 位图，极易 OOM 并拖慢磁盘 IO）
    @Volatile private var idleLoadInFlight = false
    // 记录解码失败的 GIF 索引，避免坏帧/文件损坏导致每 80ms 无限重试；刷新素材或切换 GIF 时自动复位
    @Volatile private var idleLoadFailedIndex = -1

    // 当前真正挂在 ImageView 上的位图：回收一批帧之前必须先确认它不是正在显示的那张，
    // 否则 View 下一帧绘制会抛 "Canvas: trying to use a recycled bitmap" 直接崩进程
    @Volatile private var displayedBitmap: Bitmap? = null
    // 解码串行化锁，只由后台线程持有（整批解码可能几百毫秒到数秒）
    private val loadLock = Any()
    // 帧批次 / 待回收队列 / 单飞守卫的状态锁，主线程会短暂持有，必须与解码锁分开，
    // 否则启动加载期间动画线程会一直等解码结束，表现为启动卡顿甚至 ANR
    private val stateLock = Any()

    /** 主线程回收一批帧：若其中有正在显示的位图，先换成占位图再回收 */
    private fun recycleFrames(batch: List<Bitmap>) {
        if (batch.isEmpty()) return
        val shown = displayedBitmap
        if (shown != null && batch.any { it === shown }) {
            val ph = placeholderBitmap
            try {
                if (ph != null && !ph.isRecycled) {
                    ivPet.setImageBitmap(ph)
                    displayedBitmap = ph
                } else {
                    ivPet.setImageDrawable(null)
                    displayedBitmap = null
                }
            } catch (_: Exception) {}
        }
        batch.forEach { try { it.recycle() } catch (_: Exception) {} }
    }

    private fun loadGifList() {
        gifNames = GifUtils.getGifList(this)
        if (currentGifIndex >= gifNames.size) currentGifIndex = 0
    }

    /**
     * 加载指定 GIF 的帧到 currentFrames（延迟回收旧帧避免动画线程竞争）
     * 解码阶段持 loadLock 串行化，状态修改只短暂持 stateLock —— 主线程绝不因为解码而阻塞
     */
    private fun loadFramesForGif(index: Int): List<Bitmap> = synchronized(loadLock) {
        // 列表可能在上面判空之后被后台的 loadGifList 改短（刷新素材/删除），直接下标会抛
        // IndexOutOfBoundsException 崩掉线程池线程；用 getOrNull 拿快照
        val name = gifNames.getOrNull(index)
        val loaded = if (name != null) {
            GifUtils.loadGifFrames(this, name)
        } else {
            emptyList()
        }
        // 解码期间 Service 可能已被销毁：onDestroy 已经回收过 currentFrames 并 shutdown 线程池，
        // 此时再把新批次挂到 currentFrames，就再也没有任何代码会回收它们
        // （一批最多 30 张 512x512 ≈ 30MB）。切换 / 删除 / 刷新 / 启动加载四条后台路径都会走到这里
        if (!isRunning) {
            loaded.forEach { try { it.recycle() } catch (_: Exception) {} }
            return@synchronized emptyList()
        }
        var oldFrames: List<Bitmap> = emptyList()
        // 提交新批次时必须再判一次 isRunning：上面的检查与这里之间有一条极窄的竞态窗口，
        // onDestroy 恰好在窗口内跑完（回收完 currentFrames、shutdown 线程池）后，这里再赋值就把
        // 刚解码的整批（最多 30MB）挂在已经销毁的 Service 上，再无人回收。放进锁内与
        // onDestroy 的回收串行化，并在此自行释放
        val accepted = synchronized(stateLock) {
            if (!isRunning) {
                false
            } else {
                oldFrames = currentFrames
                currentFrames = loaded
                currentFramesIndex = index
                // 记录解码结果：失败则锁定该索引不再自动重试，成功则复位
                idleLoadFailedIndex = if (loaded.isEmpty()) index else -1
                if (oldFrames.isNotEmpty()) pendingOldFrames.add(oldFrames)
                true
            }
        }
        if (!accepted) {
            loaded.forEach { try { it.recycle() } catch (_: Exception) {} }
            return@synchronized emptyList()
        }
        if (oldFrames.isNotEmpty()) {
            // 延迟回收旧帧，等待动画线程切换到新帧后再回收，避免 recycled bitmap 崩溃
            handler.postDelayed({
                synchronized(stateLock) {
                    pendingOldFrames.remove(oldFrames)
                }
                recycleFrames(oldFrames)
            }, 500)
        }
        loaded
    }

    private fun getCurrentIdleFrames(): List<Bitmap> {
        if (currentFrames.isNotEmpty()) {
            // 点击切换 / 菜单切换后 currentGifIndex 已是新索引，但 currentFrames 可能还是旧
            // 索引的待机帧；不清掉就会「播回旧 GIF」，用户看到的切换像没生效
            if (currentFramesIndex == currentGifIndex || currentFramesIndex < 0) return currentFrames
            var stale: List<Bitmap> = emptyList()
            synchronized(stateLock) {
                if (currentFramesIndex != currentGifIndex) {
                    stale = currentFrames
                    currentFrames = emptyList()
                    currentFramesIndex = -1
                    idleLoadFailedIndex = -1
                }
            }
            if (stale.isNotEmpty()) recycleFrames(stale)
        }
        val idx = currentGifIndex
        if (gifNames.isEmpty() || idx !in gifNames.indices) return emptyList()
        // 该 GIF 已确认解码失败：不再自动重试（等刷新素材 / 切换 GIF 复位）
        if (idleLoadFailedIndex == idx) return emptyList()
        // 单飞：同一时刻只允许一批待机帧解码在后台进行，避免动画帧率把线程池打满
        synchronized(stateLock) {
            if (idleLoadInFlight) return emptyList()
            idleLoadInFlight = true
        }
        try {
            val queued = postInBackground {
                try {
                    loadFramesForGif(idx)
                } finally {
                    idleLoadInFlight = false
                }
            }
            // 线程池已随 Service 关闭：任务没入队，守卫必须立刻复位，否则再也不会尝试加载
            if (!queued) idleLoadInFlight = false
        } catch (e: Exception) {
            idleLoadInFlight = false
        }
        return emptyList()
    }

    // ===== 广播接收器 =====
    private val sizeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.petgen.app.UPDATE_SIZE") {
                updatePetSize(intent.getIntExtra("size", petSize))
            }
        }
    }

    private val bubbleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.petgen.app.UPDATE_BUBBLE") loadBubbleTexts()
        }
    }

    private val soundReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.petgen.app.UPDATE_SOUND") loadSoundSettings()
        }
    }

    private val refreshGifReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.petgen.app.REFRESH_GIFS") {
                postInBackground {
                    loadGifList()
                    loadFramesForGif(currentGifIndex)
                    handler.post {
                        if (!isRunning) return@post
                        currentFrame = 0
                        Toast.makeText(this@PetFloatingService, "素材已刷新", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // ===== 动画播放 =====
    private val handler = Handler(Looper.getMainLooper())
    private var currentFrame = 0

    private val animationRunnable = object : Runnable {
        override fun run() {
            var frames = if (isPlayingCustom && customFrames.isNotEmpty()) {
                customFrames
            } else {
                getCurrentIdleFrames()
            }

            if (frames.isEmpty()) {
                handler.postDelayed(this, 100)
                return
            }

            if (currentFrame >= frames.size) {
                if (isPlayingCustom) {
                    // 自定义 GIF 播放完，回收并回到 idle
                    isPlayingCustom = false
                    // 最后显示的那张就在这批里，先换占位再回收，否则下一帧绘制会用已回收位图崩溃
                    recycleFrames(customFrames)
                    customFrames = emptyList()
                    currentFrame = 0
                    // 重新获取 idle 帧，避免访问已回收的位图
                    frames = getCurrentIdleFrames()
                    if (frames.isEmpty()) {
                        handler.postDelayed(this, 100)
                        return
                    }
                } else {
                    currentFrame = 0
                }
            }

            if (currentFrame < frames.size) {
                try {
                    ivPet.setImageBitmap(frames[currentFrame])
                    displayedBitmap = frames[currentFrame]
                } catch (_: Exception) {}
                currentFrame++
            }

            handler.postDelayed(this, 80)
        }
    }

    // ===== 气泡 =====
    private val bubbleRunnable = object : Runnable {
        override fun run() {
            try {
                if (!isPlayingCustom && ::tvBubble.isInitialized) {
                    showRandomBubble()
                }
            } catch (_: Exception) {}
            handler.postDelayed(this, (10000 + Math.random() * 30000).toLong())
        }
    }

    private fun showRandomBubble() {
        if (bubbleTexts.isEmpty()) return
        tvBubble.text = bubbleTexts.random()
        tvBubble.visibility = View.VISIBLE
        handler.postDelayed({ tvBubble.visibility = View.GONE }, 3000)
    }

    // ===== 随机表情（每 10~40 秒随机播放一个表情）=====
    private val randomEmojiRunnable = object : Runnable {
        override fun run() {
            try {
                if (!isPlayingCustom && gifNames.size > 1) {
                    playRandomEmoji()
                }
            } catch (_: Exception) {}
            handler.postDelayed(this, (10000 + Math.random() * 30000).toLong())
        }
    }

    /** 随机挑选一个与当前待机不同的 GIF，播放一遍后自动回到待机 */
    private fun playRandomEmoji() {
        val count = gifNames.size
        if (count <= 1) return
        var target = currentGifIndex
        while (target == currentGifIndex) {
            target = (Math.random() * count).toInt()
        }
        val idx = target
        // 下标来自上面的列表快照，后台线程真正执行时列表可能已被删除操作改短，
        // 直接 gifNames[idx] 会抛 IndexOutOfBoundsException 并让线程池线程直接崩掉进程
        val name = gifNames.getOrNull(idx) ?: return
        postInBackground {
            val frames = GifUtils.loadGifFrames(this, name)
            if (frames.isEmpty()) return@postInBackground
            // Service 已在后台加载期间销毁：直接回收，不入待提交队列
            if (!isRunning) {
                frames.forEach { try { it.recycle() } catch (_: Exception) {} }
                return@postInBackground
            }
            synchronized(stateLock) {
                pendingSubmitCustomFrames.add(frames)
            }
            // 入队后二次检查：若 onDestroy 已清空队列并 shutdown，post 永远不会执行，必须在此自行回收
            if (!isRunning) {
                synchronized(stateLock) {
                    pendingSubmitCustomFrames.remove(frames)
                }
                frames.forEach { try { it.recycle() } catch (_: Exception) {} }
                return@postInBackground
            }
            handler.post {
                synchronized(stateLock) {
                    pendingSubmitCustomFrames.remove(frames)
                }
                if (!isRunning) {
                    frames.forEach { try { it.recycle() } catch (_: Exception) {} }
                    return@post
                }
                if (frames.isNotEmpty()) {
                    recycleFrames(customFrames)
                    customFrames = frames
                    isPlayingCustom = true
                    currentFrame = 0
                }
            }
        }
    }

    // ===== 触摸/拖动 =====
    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var isDragging = false
    private var downTime = 0L
    private var longPressTriggered = false
    private val longPressRunnable = Runnable {
        if (!isDragging) {
            longPressTriggered = true
            showEmojiMenu()
        }
    }

    private val touchListener = View.OnTouchListener { _, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                initialX = layoutParams?.x ?: 0
                initialY = layoutParams?.y ?: 0
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                isDragging = false
                longPressTriggered = false
                downTime = System.currentTimeMillis()
                handler.postDelayed(longPressRunnable, 350)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - initialTouchX
                val dy = event.rawY - initialTouchY
                if (Math.abs(dx) > 25 || Math.abs(dy) > 25) {
                    if (!isDragging) {
                        isDragging = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                }
                if (isDragging) {
                    val lp = layoutParams
                    if (lp != null) {
                        // 夹取到屏幕内：否则可以把桌宠拖到完全出屏，之后就再也点不到、摸不回来了
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - lp.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - lp.height).coerceAtLeast(0)
                        lp.x = (initialX + dx.toInt()).coerceIn(0, maxX)
                        lp.y = (initialY + dy.toInt()).coerceIn(0, maxY)
                        try { windowManager.updateViewLayout(petView, lp) } catch (_: Exception) {}
                    }
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                val duration = System.currentTimeMillis() - downTime
                if (isDragging) savePetPosition()
                if (!isDragging && !longPressTriggered && duration < 350) {
                    playNextGif()
                    playClickSound()
                }
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                if (isDragging) savePetPosition()
                true
            }
            else -> false
        }
    }

    private fun playNextGif() {
        // gifNames 会被后台线程整批替换；先取一次快照，避免判断与取模之间列表被换成空列表导致除零
        val names = gifNames
        if (names.size <= 1) {
            currentFrame = 0
            return
        }
        val nextIndex = (currentGifIndex + 1) % names.size
        // 后台线程执行时列表可能已变短，先取名称再提交任务，避免按下标取值越界崩溃
        val nextName = names.getOrNull(nextIndex) ?: return
        postInBackground {
            val frames = GifUtils.loadGifFrames(this, nextName)
            if (frames.isEmpty()) return@postInBackground
            // Service 已在后台加载期间销毁：直接回收，不入待提交队列
            if (!isRunning) {
                frames.forEach { try { it.recycle() } catch (_: Exception) {} }
                return@postInBackground
            }
            synchronized(stateLock) {
                pendingSubmitCustomFrames.add(frames)
                currentGifIndex = nextIndex
            }
            // 入队后二次检查：Service 已销毁时 onDestroy 已清空队列，post 不会执行，需在此回收
            if (!isRunning) {
                synchronized(stateLock) {
                    pendingSubmitCustomFrames.remove(frames)
                }
                frames.forEach { try { it.recycle() } catch (_: Exception) {} }
                return@postInBackground
            }
            handler.post {
                synchronized(stateLock) {
                    pendingSubmitCustomFrames.remove(frames)
                }
                if (!isRunning) {
                    frames.forEach { try { it.recycle() } catch (_: Exception) {} }
                    return@post
                }
                if (frames.isNotEmpty()) {
                    recycleFrames(customFrames)
                    customFrames = frames
                    isPlayingCustom = true
                    currentFrame = 0
                }
            }
        }
    }

    // ===== 表情菜单 =====
    private fun showEmojiMenu() {
        if (menuView != null) return

        val menuOverlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val themedContext = android.view.ContextThemeWrapper(this, R.style.Theme_PetGen)
        menuView = LayoutInflater.from(themedContext).inflate(R.layout.pet_menu, null)
        val menuParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            menuOverlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        menuParams.gravity = Gravity.CENTER

        val menuRoot = menuView!!.findViewById<View>(R.id.menuRoot)
        val tvTitle = menuView!!.findViewById<TextView>(R.id.tvMenuTitle)
        val btnClose = menuView!!.findViewById<View>(R.id.btnMenuClose)
        val scrollContent = menuView!!.findViewById<LinearLayout>(R.id.menuContent)
        val menuScroll = menuView!!.findViewById<android.widget.ScrollView>(R.id.menuScroll)
        val btnExit = menuView!!.findViewById<TextView>(R.id.btnExitPet)

        // ScrollView 没有 android:maxHeight 这个属性，原来写在 XML 里并不生效：
        // GIF 多于 8 个时菜单会被撑到屏幕外，关闭按钮和「关闭桌宠」都点不到
        val maxMenuHeight = (resources.displayMetrics.heightPixels * 0.5f).toInt()
        menuScroll.post {
            if (menuScroll.height > maxMenuHeight) {
                val lp = menuScroll.layoutParams
                lp.height = maxMenuHeight
                menuScroll.layoutParams = lp
            }
        }

        tvTitle.text = "选择 GIF（${gifNames.size}个）"

        // 点击外部关闭（panel 不消费事件，子按钮可正常点击；点击 panel 空白会冒泡到 menuRoot 关闭）
        menuRoot.setOnClickListener { hideEmojiMenu() }
        btnClose.setOnClickListener { hideEmojiMenu() }

        // 列出所有 GIF
        scrollContent.removeAllViews()
        if (gifNames.isEmpty()) {
            val empty = TextView(this).apply {
                text = "还没有上传 GIF\n请在主界面点击「上传 GIF 表情包」"
                textSize = 14f
                setTextColor(0xFF888888.toInt())
                gravity = android.view.Gravity.CENTER
                setPadding(0, 40, 0, 40)
            }
            scrollContent.addView(empty)
        } else {
            gifNames.forEachIndexed { index, name ->
                val item = createMenuItem(name, index == currentGifIndex)
                item.setOnClickListener { switchToGif(index) }
                item.setOnLongClickListener {
                    deleteGifFromMenu(name)
                    true
                }
                scrollContent.addView(item)
            }
        }

        btnExit.setOnClickListener {
            hideEmojiMenu()
            stopSelf()
        }

        try {
            windowManager.addView(menuView, menuParams)
        } catch (e: Exception) {
            menuView = null
        }
    }

    private fun switchToGif(index: Int) {
        // 菜单里的下标来自建菜单那一刻的列表快照，期间若有后台刷新/删除把列表改短，
        // 直接把越界值写进 currentGifIndex 会让 getCurrentIdleFrames 永远返回空、桌宠变空白
        // 先取快照：gifNames 可能被后台线程并发替换，两次读取之间变空会让 coerceIn(0, -1) 抛异常
        val names = gifNames
        if (names.isEmpty()) return
        val target = index.coerceIn(0, names.size - 1)
        currentGifIndex = target
        isPlayingCustom = false
        // 正在播的这批里可能就有屏幕上的那张，先摘下来再回收
        recycleFrames(customFrames)
        customFrames = emptyList()
        // 待机帧若还是旧 GIF 的，立刻清掉：动画线程下一帧就会去加载新索引，
        // 不用再排一次后台解码（否则动画线程和这里会各解一遍同一批帧）
        var stale: List<Bitmap> = emptyList()
        synchronized(stateLock) {
            if (currentFramesIndex != target) {
                stale = currentFrames
                currentFrames = emptyList()
                currentFramesIndex = -1
            }
        }
        if (stale.isNotEmpty()) recycleFrames(stale)
        idleLoadFailedIndex = -1
        currentFrame = 0
        hideEmojiMenu()
        Toast.makeText(this, "已切换到 GIF ${target + 1}", Toast.LENGTH_SHORT).show()
    }

    private fun deleteGifFromMenu(name: String) {
        val names = gifNames
        if (names.size <= 1) {
            Toast.makeText(this, "至少保留一个 GIF", Toast.LENGTH_SHORT).show()
            return
        }
        val removedIndex = names.indexOf(name)
        postInBackground {
            GifUtils.deleteGif(this, name)
            // 目录扫描与索引夹取均放后台线程，避免主线程 listFiles 造成卡顿/ANR
            loadGifList()
            // 删除项在当前位置之前时，后面的 GIF 整体前移一位，当前索引必须同步 -1，否则会莫名跳到下一个表情
            if (removedIndex >= 0 && removedIndex < currentGifIndex) {
                currentGifIndex--
            }
            if (currentGifIndex !in gifNames.indices) currentGifIndex = 0
            if (isRunning) {
                loadFramesForGif(currentGifIndex)
            }
            handler.post {
                if (!isRunning) return@post
                currentFrame = 0
                hideEmojiMenu()
                Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun createMenuItem(name: String, isActive: Boolean): View {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(40, 24, 40, 24)
            gravity = android.view.Gravity.CENTER_VERTICAL
            if (isActive) setBackgroundColor(0x1A4CAF50)
        }
        val indicator = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(12, 12)
            setBackgroundColor(if (isActive) 0xFF4CAF50.toInt() else 0xFFCCCCCC.toInt())
        }
        val label = TextView(this).apply {
            text = "  GIF ${gifNames.indexOf(name) + 1}"
            textSize = 15f
            setTextColor(if (isActive) 0xFF2E7D32.toInt() else 0xFF333333.toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val hint = TextView(this).apply {
            this.text = "长按删除"
            textSize = 11f
            setTextColor(0xFFAAAAAA.toInt())
        }
        layout.addView(indicator)
        layout.addView(label)
        layout.addView(hint)
        return layout
    }

    private fun hideEmojiMenu() {
        menuView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        menuView = null
    }

    /** 记住拖动后的位置：否则每次重新启动桌宠都会跳回固定的左上角 */
    private fun savePetPosition() {
        val lp = layoutParams ?: return
        try {
            prefs.edit().putInt(MainActivity.KEY_POS_X, lp.x).putInt(MainActivity.KEY_POS_Y, lp.y).apply()
        } catch (_: Exception) {}
    }

    // ===== 大小 =====
    private fun updatePetSize(size: Int) {
        // 存档可能来自旧版本/被外部改写，夹取到合法区间，避免负尺寸让 WindowManager 直接抛异常
        petSize = size.coerceIn(80, 800)
        val lp = layoutParams ?: return
        val px = dpToPx(petSize)
        lp.width = px
        lp.height = px
        // 变大后原坐标可能让桌宠越出屏幕，同步夹取回来，否则右下角的桌宠会被裁掉一半
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - px).coerceAtLeast(0)
        val maxY = (dm.heightPixels - px).coerceAtLeast(0)
        lp.x = lp.x.coerceIn(0, maxX)
        lp.y = lp.y.coerceIn(0, maxY)
        try { windowManager.updateViewLayout(petView, lp) } catch (_: Exception) {}
    }

    // ===== 生命周期 =====

    /**
     * startForegroundService 要求服务在 5 秒内调用 startForeground，否则系统直接判 ANR 崩掉。
     * 以前它放在 onCreate 末尾，若 addView 抛 SecurityException（悬浮窗权限刚被撤销）会先
     * stopSelf()+return，永远走不到 startForeground，必崩。现在在 onCreate 最开始就调用。
     */
    private fun startForegroundNow() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, buildNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: Exception) {
            // 兜底：不带类型启动
            try { startForeground(NOTIFICATION_ID, buildNotification()) } catch (_: Exception) {}
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        // 必须在任何可能提前 return 的逻辑之前调用，见 startForegroundNow 注释
        startForegroundNow()
        prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
        petSize = prefs.getInt(MainActivity.KEY_SIZE, MainActivity.DEFAULT_SIZE).coerceIn(80, 800)
        loadBubbleTexts()
        loadSoundSettings()

        // 初始化音效
        soundPool = SoundPool.Builder()
            .setMaxStreams(3)
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_GAME)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            ).build()
        duckSoundId = soundPool?.load(this, R.raw.duck, 1) ?: 0
        bingbingSoundId = soundPool?.load(this, R.raw.bingbing, 1) ?: 0

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        petView = LayoutInflater.from(this).inflate(R.layout.pet_floating, null)
        ivPet = petView.findViewById(R.id.ivPet)
        tvBubble = petView.findViewById(R.id.tvBubble)
        // 没素材时显示默认占位
        placeholderBitmap = createPlaceholderBitmap()
        ivPet.setImageBitmap(placeholderBitmap)
        displayedBitmap = placeholderBitmap

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        layoutParams = WindowManager.LayoutParams(
            dpToPx(petSize), dpToPx(petSize),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 恢复上次拖动的位置；存档可能来自旧版本或已被改坏，夹回屏幕内
            val dm = resources.displayMetrics
            val maxX = (dm.widthPixels - width).coerceAtLeast(0)
            val maxY = (dm.heightPixels - height).coerceAtLeast(0)
            x = prefs.getInt(MainActivity.KEY_POS_X, 100).coerceIn(0, maxX)
            y = prefs.getInt(MainActivity.KEY_POS_Y, 300).coerceIn(0, maxY)
        }

        petView.setOnTouchListener(touchListener)

        try {
            windowManager.addView(petView, layoutParams)
        } catch (e: Exception) {
            e.printStackTrace()
            stopSelf()
            return
        }

        // 注册广播（NOT_EXPORTED 防止任意 App 伪造广播操控桌宠）
        try {
            val fSize = IntentFilter("com.petgen.app.UPDATE_SIZE")
            val fBubble = IntentFilter("com.petgen.app.UPDATE_BUBBLE")
            val fRefresh = IntentFilter("com.petgen.app.REFRESH_GIFS")
            val fSound = IntentFilter("com.petgen.app.UPDATE_SOUND")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(sizeReceiver, fSize, Context.RECEIVER_NOT_EXPORTED)
                registerReceiver(bubbleReceiver, fBubble, Context.RECEIVER_NOT_EXPORTED)
                registerReceiver(refreshGifReceiver, fRefresh, Context.RECEIVER_NOT_EXPORTED)
                registerReceiver(soundReceiver, fSound, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ContextCompat.registerReceiver(this, sizeReceiver, fSize, ContextCompat.RECEIVER_NOT_EXPORTED)
                ContextCompat.registerReceiver(this, bubbleReceiver, fBubble, ContextCompat.RECEIVER_NOT_EXPORTED)
                ContextCompat.registerReceiver(this, refreshGifReceiver, fRefresh, ContextCompat.RECEIVER_NOT_EXPORTED)
                ContextCompat.registerReceiver(this, soundReceiver, fSound, ContextCompat.RECEIVER_NOT_EXPORTED)
            }
        } catch (e: Exception) { e.printStackTrace() }

        // 启动动画、气泡和随机表情
        handler.post(animationRunnable)
        handler.postDelayed(bubbleRunnable, 5000)
        handler.postDelayed(randomEmojiRunnable, 10000)

        // 后台加载素材目录与初始帧，避免主线程磁盘 I/O 造成启动卡顿/ANR
        postInBackground {
            loadGifList()
            loadFramesForGif(currentGifIndex)
        }

    }

    /**
     * 已经在前台时再 startForegroundService 一次，系统仍要求这次也调用 startForeground；
     * 不覆盖 onStartCommand 就由默认实现返回 START_STICKY_COMPATIBILITY（不重启），
     * 进程被系统回收后桌宠就消失了。这里显式返回 START_STICKY 并再补一次 startForeground。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNow()
        return START_STICKY
    }

    private var placeholderBitmap: Bitmap? = null

    private fun createPlaceholderBitmap(): Bitmap {
        val size = 512
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val cx = size / 2f
        val cy = size / 2f
        // 蓝色圆形身体
        paint.color = 0xFF4A90D9.toInt()
        canvas.drawCircle(cx, cy, size * 0.40f, paint)
        // 白色爪印：掌垫 + 四指（坐标均相对圆心，确保在圆内可见）
        paint.color = 0xFFFFFFFF.toInt()
        val padW = size * 0.14f
        val padH = size * 0.10f
        val padTop = cy + size * 0.04f
        canvas.drawOval(cx - padW, padTop, cx + padW, padTop + padH, paint)
        val toeR = size * 0.045f
        val toeY = cy - size * 0.08f
        for (dx in floatArrayOf(-size * 0.13f, -size * 0.045f, size * 0.045f, size * 0.13f)) {
            canvas.drawCircle(cx + dx, toeY, toeR, paint)
        }
        return bmp
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "桌宠服务", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("桌宠运行中")
            .setContentText("点击返回主界面")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        ioExecutor.shutdown()
        try { unregisterReceiver(sizeReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(bubbleReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(refreshGifReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(soundReceiver) } catch (_: Exception) {}
        try { soundPool?.release() } catch (_: Exception) {}
        soundPool = null
        hideEmojiMenu()
        try { windowManager.removeView(petView) } catch (_: Exception) {}
        // 回收位图（含被替换后仍在延迟队列里的旧帧批次，防止泄漏）
        // currentFrames 的回收必须与 loadFramesForGif 的提交同锁：否则刚解码完的批次可能在
        // “已判 isRunning”与“真正赋值”的窗口里漏到销毁之后，再无人回收
        var idleFrames: List<Bitmap> = emptyList()
        var playingFrames: List<Bitmap> = emptyList()
        synchronized(stateLock) {
            idleFrames = currentFrames
            playingFrames = customFrames
            currentFrames = emptyList()
            currentFramesIndex = -1
            customFrames = emptyList()
            pendingOldFrames.forEach { batch ->
                batch.forEach { try { it.recycle() } catch (_: Exception) {} }
            }
            pendingOldFrames.clear()
        }
        // 回收尚未提交到主线程的自定义帧批次（回调已被移除，需在此统一兜底）
        synchronized(stateLock) {
            pendingSubmitCustomFrames.forEach { batch ->
                batch.forEach { try { it.recycle() } catch (_: Exception) {} }
            }
            pendingSubmitCustomFrames.clear()
        }
        idleFrames.forEach { try { it.recycle() } catch (_: Exception) {} }
        playingFrames.forEach { try { it.recycle() } catch (_: Exception) {} }
        placeholderBitmap?.let { try { it.recycle() } catch (_: Exception) {} }
        placeholderBitmap = null
        // 视图已移除，之后不会再有任何绘制，清掉显示引用
        displayedBitmap = null
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
