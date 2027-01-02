# 桌宠生成器

[English](README.en.md) | [中文](README.md)

一个安卓桌面宠物生成器——上传任意 GIF 表情包，自动变成可互动的桌面悬浮窗桌宠。

> **本项目由 AI（豆包）辅助生成**，代码、图标生成脚本、项目结构均由 AI 完成。欢迎自由使用、修改和分发。

## 下载

**[点此下载最新 APK](https://github.com/fish133/pet-generator/releases/download/latest/pet-generator-latest.apk)**（Releases 当前为 v2.7.0，debug 签名）

> 源码已更新到 **v2.7.2**（versionCode 64）。仓库尚未配置正式签名 secrets，CI 还产不出正式签名包，Releases 上的 latest 仍是 v2.7.0 的 **debug 签名**包。可直接安装，但与正式签名版不兼容，**安装前请先卸载旧版本**。配置好 CI 签名 secrets 后会自动产出 v2.7.2 正式签名包。

也可在 [Releases 页面](https://github.com/fish133/pet-generator/releases/tag/latest) 查看。

## 界面展示

![主界面](screenshot-main.jpg)

## 功能特性

- **上传 GIF 即桌宠**：从相册选择任意 GIF，自动拆帧
- **帧数可选**：上传时可选 12帧 / 15帧 / 30帧，平衡流畅度与细腻度
- **上传前裁剪**：选完 GIF 后拖两个滑块挑要保留的片段（按时长百分比），只提取这一段里的帧
- **宠物包导入导出**：把 GIF 表情和气泡/音效/大小打包成 zip，导出到文件或分享给朋友；导入时合并 GIF 并套用包里的外观设置
- **短按切换 GIF**：点击桌宠切换到下一个 GIF 播放
- **随机表情**：每 10~40 秒随机播放一个 GIF 表情，播完自动回到待机
- **点击音效**：可选鸭子音效或冰冰冰音效，开启后短按桌宠发声
- **长按菜单**：打开表情菜单，切换待机 GIF、长按删除、关闭桌宠
- **自定义大小**：滑块调节 80~800dp
- **自言自语气泡**：自定义文案（每行一句），10~40秒随机弹出
- **自由拖动**：按住桌宠拖到屏幕任意位置
- **多 GIF 管理**：按需切换，内存友好（只加载当前播放的帧）

## 系统要求

- Android 7.0（API 24）及以上，已测试兼容 Android 16

## 使用说明

1. 安装并打开 App
2. 选择 GIF 帧数（12/15/30）
3. 点击「上传 GIF 表情包」，从相册选择一个 GIF
4. 在弹窗里拖动滑块选择要保留的片段，点「提取片段」
5. 等待解析完成（提示"已提取 N 帧"）
6. 点击「启动桌宠」，授权悬浮窗权限
7. 桌宠出现在屏幕上

**操作：** 短按切换GIF · 长按打开菜单 · 拖动移动位置

**音效：** 在主界面气泡文案下方打开「连续点击音效」开关，选择鸭子或冰冰冰音效即可。

## 更新历史

### v2.7.2
- 修复导入宠物包只校验字节数、不校验像素尺寸的问题：超大尺寸的帧（压缩后体积可以很小）会在播放解码时 OOM 崩进程；导入/导出现在都按文件头检查帧宽高（上限 1024px），`loadGifFrames` 按最长边用 `inSampleSize` 采样解码并兜住 `Throwable`（含 OOM）
- 修复导出不设上限、自己导出的包可能导不回来：导出前按导入侧同一组上限预检（GIF ≤200、单 GIF ≤30 帧、总条目 ≤6400、总大小 ≤300MB、帧尺寸 ≤1024px、单帧 ≤8MB、manifest ≤256KB），超出直接报错；条目上限从 6000 调到 6400 以容纳 200×30 帧 + manifest + 目录条目
- 修复导入后 `UPDATE_SIZE` 广播不带 `size`（服务端取回旧值，空操作）：现在带上导入后的尺寸
- 修复旧版（v2.7.0）导入的超长 GIF 仍可能 OOM、导出被拒：播放和导出统一只取前 30 帧；导入遇到超过 30 帧的 GIF 会明确报错，不再静默过滤
- 修复刚启动时 `gifCount` 还没回填，点「导出宠物包」误报「还没有可导出的 GIF」

### v2.7.1
- 修复导入宠物包可能 OOM：单个 GIF 帧数上限从 120 收紧到 30（与上传界面 30 帧上限一致），避免第三方或被改过的包让播放时整批 512×512 位图（120 帧约 120MB）撑爆内存
- 修复 zip 条目上限可被目录条目绕过：导入校验现在把目录条目也计入条目总数，防止海量空目录绕过上限空转

### v2.7.0
- 新增上传前裁剪：选完 GIF 先读时长，弹窗里用「开始 / 结束」两个滑块挑片段，只提取这一段里的帧，不再只能整段均匀抽帧
- 新增宠物包导入导出：主界面「宠物包」卡片可把 GIF 表情 + 气泡文案 + 大小 + 音效设置打包成 zip 导出，也能从 zip 导入；导入会按同名覆盖合并 GIF 并套用包里的外观设置（带路径/大小/条目数校验）

### v2.6.3
- 修复切换 / 删除 GIF 时素材列表被后台并发替换导致的越界、除零隐患（先取列表快照再计算下标）

### v2.6.2
- 修复启动桌宠时可能直接崩溃：`startForeground` 调用时机太晚（放在 `onCreate` 末尾，`addView` 失败提前返回时 5 秒内没调到它）
- 补上 `onStartCommand` 返回 `START_STICKY`，进程被系统回收后桌宠会自动恢复
- 修复点击/菜单切换 GIF 后又闪回旧图的问题
- 修复素材多时 GIF 菜单超出屏幕（`ScrollView` 的 `maxHeight` 原写法无效）、关闭按钮点不到
- 修复删除/刷新素材时按旧下标取 GIF 名导致的越界崩溃

### v2.6.1
- 修复浅色导航栏上导航键几乎不可见：Android 8.0+ 启用深色导航图标，7.x 保持默认深色导航栏

### v2.6.0
- 界面重构：主卡 + 分组卡片布局，统一配色、圆角与层级
- 主操作按钮进头部卡片，滑块占满卡片宽度，输入框统一圆角边框

### v2.5.8
- 修复发布包未签名、下载后装不上（INSTALL_PARSE_FAILED_NO_CERTIFICATES）：缺少签名 secrets 时 CI 现在直接失败，并在打包后校验签名
- 修复桌宠尺寸单位错误：dp 存档被当成像素赋给 WindowManager.LayoutParams，density 3 的机器上比标示小约三倍
- 主界面预览图接上首帧，不再白占一块空白；无素材时自动隐藏
- 记住拖动后的位置，重启不再跳回左上角

### v2.4.1
- 修复超大 GIF 上传时按原始尺寸建 Bitmap 导致的 OOM 崩溃，现限制工作尺寸
- 帧数估算加密采样（20ms 步长、2px 采样），减少快速动画漏帧导致 GIF 不动
- 帧数估算采样上限提升到 16 秒，长 GIF 后半段动画不再丢失
- 随机表情首次触发从 8 秒修正为 10 秒，与 10~40 秒节奏一致

### v2.4.0
- 新增随机表情：每 10~40 秒随机播放一个 GIF 表情，播完自动回到待机
- 与「自言自语气泡」同节奏，桌宠更生动

### v2.3.4
- 安全：广播 NOT_EXPORTED，防止任意 App 操控桌宠
- 逻辑：GIF 帧数估算加迭代上限，防止超长 GIF 卡死
- 性能：线程池替代频繁 new Thread
- 资源：移除 Android 13+ 无效的 READ_EXTERNAL_STORAGE
- 显示：重写占位图坐标，确保无素材时可见

### v2.3.3
- 修复大小存档越界导致 SeekBar 启动崩溃
- 存档尺寸夹取到 80~800dp 合法范围

### v2.3.2
- 正式签名发布（release keystore），不再是 debug 证书
- 安装不再提示安全警告

### v2.3.1
- 修复 loadFramesForGif 立即回收旧 Bitmap 导致动画线程黑屏/崩溃
- 改为延迟 500ms 回收旧帧，等待动画切换到新帧后再释放内存

### v2.3.0
- 新增点击音效：鸭子音效 + 冰冰冰音效（二选一）
- 音效开关位于气泡文案下方，开启后短按桌宠发声
- 桌宠大小范围扩大到 80~800dp，默认 280dp

### v2.2.2
- 修复 loadFramesForGif 多线程竞争导致的 Bitmap 回收崩溃
- getCurrentIdleFrames 不再在主线程执行文件 I/O
- MainActivity GIF 数量统计移到后台线程

### v2.2.0
- 上传 GIF 时可选择帧数：12帧 / 15帧 / 30帧
- 12帧更流畅省内存，30帧更细腻

### v2.1.0
- 包名重构：com.doubao.pet.littlewhale → com.petgen.app
- 主题名改为 Theme.PetGen
- 修复长按菜单崩溃（移除主题属性依赖）

## 构建方法

环境：JDK 17 + Android SDK (platform 34) + Gradle 8.2

```bash
pip install Pillow && python3 generate_icon.py
gradle assembleRelease
```

Release 签名口令和 keystore 不进 Git：本地可在 `local.properties` 配置 `petgen.keystoreFile`、`petgen.storePassword`、`petgen.keyAlias`、`petgen.keyPassword`；CI 从 GitHub Secrets 注入环境变量。

## 技术要点

- 悬浮窗：WindowManager + TYPE_APPLICATION_OVERLAY
- 前台服务：specialUse 类型，兼容 Android 14+
- GIF 解析：android.graphics.Movie 逐帧提取，均匀采样
- 音效播放：SoundPool 低延迟，支持连续快速点击
- 内存优化：按需加载帧，Bitmap 及时回收
- 广播通信：主界面与 Service 本地广播（NOT_EXPORTED）同步

## 项目结构

```
app/src/main/java/com/petgen/app/
├── MainActivity.kt          # 主界面
├── PetFloatingService.kt    # 悬浮窗服务
├── GifUtils.kt              # GIF解析工具
└── PetPackUtils.kt          # 宠物包导入导出
app/src/main/res/raw/
├── duck.mp3                 # 鸭子音效
└── bingbing.mp3             # 冰冰冰音效
generate_icon.py             # 图标生成脚本
screenshot-main.jpg          # 界面截图
.github/workflows/build.yml  # 自动发布APK
```

## 开源协议

MIT License
