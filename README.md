# ePass Next 手机管理器

Next 手机端独立工程。Android 使用独立应用 ID `cc.iccmc.epassnext.manager`，可与原版管理器并排安装。系统浅色使用孤星，系统深色使用 Sable Ops。[移动 UI 规范](docs/UI规范.md)

| 目录 | 内容 |
| --- | --- |
| `androidApp/` | Android 主应用、BLE 和 Wi-Fi 连接、设备与素材管理、图片导入导出 |
| `cast/` | Android 屏幕采集、素材与投屏共用的 x265 编码、扫码与无线副屏发送 |
| `shared/` | Kotlin Multiplatform，含共用 Compose 设备标识、配色、无线文件与 OTA 协议、Logo 索引图处理 |
| `iosApp/` | iOS 宿主、Xcode 工程和本地网络入口。共享代码以 EPassShared 框架链接 |

## Android

在本目录使用 JDK 17 或 21，并将 `ANDROID_HOME` 指向安装了 Android 36.1 平台及项目指定 NDK 的 SDK。首次构建会解析 Gradle 依赖和校验 x265 源码。

```sh
./gradlew :androidApp:assembleDebug :androidApp:testDebugUnitTest :cast:testDebugUnitTest
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

[Next 管理器入口](https://epnext.iccmc.cc/app) 可唤起已安装的 Android 版。配网、蓝牙和无线副屏组合码共用 `https://epnext.iccmc.cc/pair#`，用 App 内扫码器可直接解析。首页「无线连接」打开 BLE 设备选择器。BLE 通信采用 v1 应用层加密协议（ECDH P-256 + HKDF-SHA256 握手与全通道 AES-128-GCM 加密，绑定凭据使用 Android Keystore 加密保存，不触发系统蓝牙配对弹窗）：可点击「扫码配对新设备」扫描板上「设置 → 连接与设备 → 蓝牙与设备 → 配对新设备」的 `mode=ble` 二维码一步配对，也可直接点选广播列表中的设备走 6 位数字比对或统一齿轮救援态 15 秒内短按电源键确认配对。连接后，首页显示自定义设备名（支持重命名最多 32 字节 UTF-8 与清除本机绑定）、设备标识、固件、电池和连接状态。底栏依次为「设备」「扩列图」「素材」「擦身通信」「应用」。底栏「扩列图」直接浏览和管理通行证上的扩列图。

用 `./gradlew :androidApp:assembleRelease` 构建未签名的 ARM64 发行包。Release 保留 R8 代码优化和代码、资源裁剪，通过 `-dontobfuscate` 关闭名称混淆。两个构建类型都压缩 DEX 与原生库。安装时系统会解压原生库，APK 大小只代表分发体积。应用与编码模块的 NDK 版本统一在 [版本目录](gradle/libs.versions.toml) 指定。

素材编辑器的图层以原始 `.c8` 文件放在 `androidApp/src/main/assets/material_editor/c8/`。不要额外打包为 `.gz`，发行构建会解压并移除该后缀，导致运行时按原名读取失败。

### 管理器更新

手机管理器启动或回到前台时自动检查 [Android 版本清单](https://epmanifest.iccmc.cc/android/manifest.json)，24 小时内不重复自动检查。发现新版时，手机「设备」页会显示更新日志，「管理器更新」入口会显示红点。「稍后提醒」保留红点，下一次自动检查时可再次提醒。「跳过此版本」隐藏该版本的红点和自动提醒。自动检查失败时不打扰使用，随时可在手机「设备 → 管理器更新」手动检查。

有新版且签名证书一致时，点「立即更新」用浏览器下载 APK，再用系统安装器更新。调试版和发布版签名不同时无法覆盖安装。卸载前先导出本机素材，并留意应用的配对记录也会被清除。

Android App Links 使用 [站点关联文件](https://epnext.iccmc.cc/.well-known/assetlinks.json) 中的 Next 包名和发布证书。发布后检查关联文件、安装包和清单的证书摘要一致。清单由本仓库的发布工具生成。

在 `mobile_app/` 目录中用 [清单工具](tools/android_manifest.py) 校验已签名 APK、包名、版本和站点关联。构建工具目录可用 `--build-tools` 指定。发布前检查版本号递增，先传 APK，核对下载文件与清单 SHA-256 相符后再传 `manifest.json`。首次发布前清单只有包名和 `available: false`。

```sh
python3 tools/android_manifest.py "$SIGNED_APK" "$OUTPUT" --changelog "$CHANGELOG"
```

### 扫码配对

在通行证「设置 → 连接与设备 → 蓝牙与设备 → 配对新设备」打开二维码，手机点「无线连接 → 扫码配对新设备」。如果用系统相机扫码后进入了网页，也可直接在管理器内扫描同一个码。Android 收到 `https://epnext.iccmc.cc/pair#` 的蓝牙配对链接后会显示设备选择框。首次授权附近设备后会继续配对，未找到设备时可在框内查看原因并重新扫码。

### 通行证设置和文件管理

- 「设备 → ePass 设置」读写通行证的亮度、主题、启动选项、跳过入场动画、隐藏信息层、切换模式和间隔、低电量自动关机。每次调整单独保存并显示设备返回的结果。请先让通行证回到主界面。启动选项在关机再开机后生效。
- 可在同一页设置日期和时间、切换自动校时、同步手机时间。「无线网络」验证 2.4 GHz 局域网后替换通行证的已保存网络，也可忘记该网络。飞行模式和蓝牙策略由通行证本机管理。
- 手机「设备 → 文件管理」默认打开通行证的 `/root`。滑到列表末尾附近会自动读取下一页。点路径中的目录名可返回该级，点铅笔图标可直接打开路径。打开文件后可预览文本、十六进制或图片。点「跳转」可输入字节偏移量，例如 `256` 或 `0x100`。
- 在目录中点右上角的「新建文件夹」图标，输入名称后点「创建」。手机通过蓝牙在当前目录下新建文件夹并刷新列表，无需启动热点。此功能需要支持蓝牙 `mkdir` 的 BMC 固件。同名文件或文件夹不会被覆盖。
- 文件管理上传时可编辑设备目标路径，校验通过后才覆盖同名文件。上传或下载不超过 64 KiB 的文件用蓝牙，更大的文件自动申请临时 Wi-Fi。最后一个使用热点的操作结束后会关闭热点，Android 需要时会弹出系统联网授权。
- 「设备 → 调试工具」集中提供设备控制、强制校时、实时日志、诊断采集、网络配置和设备信息。无线终端从设备页进入。

上述功能需要配套的 BMC、Linux 文件服务和主界面。设备端操作见 [ePass Next 指南](https://epnext.iccmc.cc/docs)。

### 擦身通信

底栏「擦身通信」在蓝牙连接后读取总开关、广播策略、本机名片和通行证上的擦身名册。「擦身总开关」默认关闭，首次打开需要确认提醒。通行证保存确认状态，关闭再开启无需重复确认。广播策略可选仅开机或自动。

可以编辑昵称、签名，选择预设徽章或从图片裁剪 32 × 32 四色徽章。更换匿名 ID 在点「写入名片」后生效。写入会回读整张名片核对。写入名片和修改策略都不会改变总开关。通行证开启擦身并拥有名片后自行离线交换，Android 不消费 BMC 中的待同步记录。

打开「擦身通信 → 徽章库」，上方是手机里的「我的徽章」，末尾的「＋ 新建」从空白画布开始。分割线下是 24 款预设。离线点选已有图案可绘制副本，点「下一步」命名后保存。长按本机徽章或点「管理」可前移、后移、重命名或删除，删除前会再次确认。已有的单份本机画稿会显示为「画稿 01」。

连接后在「编辑名片」或「制作名片」点徽章名称或「选择徽章」打开图库。也可以直接点「像素画编辑器」修改当前图案。「完成」只更新名片草稿，点「保存到徽章库」可另存到手机，点「写入名片」才发送到通行证。

「擦身名册」的每条记录也可点「保存到徽章库」，取名后保存在手机中，不复制对方的昵称、签名和匿名 ID。相同图案会显示已有收藏名。手机与通行证的本地徽章库各自独立，删除收藏不会更改名片。

画布支持单指绘制和双指缩放、平移。点百分比恢复全图，点网格图标切换辅助线。可以使用画笔、直线、填充、取色和橡皮，左右和上下对称可叠加。色板的第一格是橡皮使用的背景色。选中色块再点「调色」会改变使用该色号的所有像素。点「导入」从图片取景，右上角「⋮」可从徽章库选图、旋转、翻转或清空。每笔操作和整图修改均可撤销、重做。

自定义徽章的签名上限为 153 个 UTF-8 字节。若原签名过长，编辑页会保留文字并提示缩短。打开预设后未修改或撤销到原样时保留预设编码。

### 手机投屏

连接 BLE 后，设备停在主界面时点「手机投屏」。手机连接设备热点后自动启动「无线副屏」，已打开时直接复用。其他前台应用需要先手动退出。按 Android 提示确认联网和屏幕共享。结束时可查看板端返回的显示帧数。

设备支持指定管理热点信道且手机主 Wi-Fi 在 2.4 GHz 信道 1～11 时，手机会请求同信道热点。排查双连接卡顿可用 `adb shell cmd wifi status` 核对两条连接的频率，使用 `adb logcat -s ePassCast:D` 查看硬编码目标码率的变化和结束回执。

已配对的开发机可通过 `./gradlew :androidApp:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=cc.iccmc.epassnext.wireless.WifiBoardTest -Pandroid.testInstrumentationRunnerArguments.epassAddress="$BMC_MAC"` 验证真实热点下的普通文件原子替换和批量读写。测试使用设备 `/tmp` 下的随机路径，结果见 `adb logcat -s WifiBoard:I`。未指定地址时跳过此测试。

需要从设备控制手机时，在投屏启动弹窗中勾选「投屏时使用蓝牙键鼠」。发出第一帧后，管理器自动切换到键鼠地址。首次使用需确认 Android 系统蓝牙配对，取消配对仍可继续共享画面。滑动触摸条滚动，轻触左键，长按右键，短按机身键打开菜单输入字符或移动鼠标。共享单个应用时，键鼠仍操作手机当前前台窗口。

停止投屏后，通行证断开系统键鼠，管理器自动重连日常管理地址。系统保留键鼠配对记录。管理器的设备选择器只列出正在广播管理服务的设备。请同时更新 BMC 和管理器，首次连接时重新扫描。测试参数 `BMC_MAC` 使用扫描到的管理地址。

### 启动诊断和无线终端

连接蓝牙后，在「调试工具」点「诊断采集」会先订阅 BMC 日志和 APP UART，再由 BMC 复位 APP。可在启动过程中切到后台，通过采集通知返回。点「完成采集」会接收尾部数据、保存 UTF-8 TXT 并弹出系统分享窗格。文件用 `[BMC]`、`[UART]` 区分来源，并标出本次复位请求。检测到断链或缺失时会在文件结尾说明；最近的文件可再次分享。

从设备首页进入「无线终端」可通过 BLE 与 APP 调试串口交互。命令行模式发送整行与回车，逐字模式可配合 Ctrl-C、Tab、退格和方向键使用。采集、实时日志预览和交互终端共用板上的 BLE 通知通道，同一时间只开放一个。

### 在线素材库

「素材 → 在线」用 Compose 直接读取 [Next 素材清单](https://epmanifest.iccmc.cc/operators/next/manifest.json)。可搜索姓名、编号、学校与社团，按作品、原版、高清重制、AI动态和入场动画筛选。卡片显示 ZIP 下载大小。点封面查看资料和循环预览，点「导入本机」校验大小、SHA-256 和 UUID 后保存，同一 UUID 不重复导入。

在「素材 → 本机」点素材卡片或「⋮ → 预览」会自动静音循环播放本地视频，点「返回封面」可查看静图。点「⋮ → 文件信息」查看 UUID、描述、屏幕规格和文件列表。本机素材显示解包后所有文件的总大小，多选时汇总。通行证列表读取设备索引中的大小。新素材使用 epconfig v3，设备索引与播放器需同时支持 v3。

### 素材压制

在「素材」新建时选择手机系统能解码为 8 位 YUV 4:2:0 的视频，分别裁剪循环和可选的入场片段。HDR 输入要求 Android 12 及以上，且系统解码器支持转为 SDR。两段固定输出 720×1280、最高 60 fps 的 H.265 MP4，不含音轨。画面按预览方向旋转，文件无需旋转标记。编码由投屏模块中的同一份 x265 完成。导入已有素材和在线下载不受影响。

在「叠加」里选择通行证模板。明日方舟可选预设标志和职业图标，终末地可设不透明信息牌，蔚蓝档案可上传校徽、社团徽标和作品标志。选择蔚蓝档案整图后只使用透明叠加图，移除整图可继续编辑资料。其余七套共用姓名、别名、分组、角色、编号、标签、台词、说明和 0–5 星级，切换时保留这些内容。输入的出现时间以毫秒计，导出到 `epconfig.json` v3 时转换为微秒。手机显示资料示意，设备负责排版和动画。

在开发测试手机上安装 Debug 和对应的测试 APK 后，可用下面的命令验证旋转、裁剪、截取、帧率上限、取消清理和并发软件投屏编码。主机的 FFmpeg 只用来生成测试片。测试不会启动屏幕共享。

```sh
./gradlew :androidApp:assembleDebug :androidApp:assembleDebugAndroidTest
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb install -r -t androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk
pkg=cc.iccmc.epassnext.manager
tmp=$(mktemp -d)
ffmpeg -f lavfi -i testsrc2=s=960x540:r=120:d=1.5 -f lavfi -i sine=d=1.5 \
    -c:v libx264 -bf 3 -pix_fmt yuv420p -c:a aac "$tmp/source.mp4"
ffmpeg -display_rotation 90 -i "$tmp/source.mp4" -c copy "$tmp/portrait.mp4"
adb shell -T "run-as $pkg sh -c 'mkdir -p cache && cat >cache/material-test-input.mp4'" < "$tmp/portrait.mp4"
adb shell am instrument -w -e materialFixture true \
    -e class cc.iccmc.epassnext.manager.MaterialVideoExportTest,cc.iccmc.epass.cast.SoftwareEncoderTest \
    "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb exec-out run-as "$pkg" cat cache/material-test-loop.mp4 > "$tmp/loop.mp4"
adb exec-out run-as "$pkg" cat cache/material-test-intro.mp4 > "$tmp/intro.mp4"
```

用 `ffprobe` 检查两条视频的编码、尺寸和帧数，再用启用了 HEVC 的 `srgnvdec_play -H` 验证单切片及显示顺序。主机仿真不包含板端硬件解码和实际显示。

### 校时与素材批传

BLE 连接成功后，App 会发送一次与 `epntool sync-time` 相同的普通校时请求，由 BMC 的自动校时开关决定是否应用。由同一次 BLE 连接切入 Wi-Fi 时共用已有结果。「强制校时」等同于 `epntool sync-time --force`，会提交手机当前时间和 UTC 偏移并检查设备回执，板端开关保持原值。

在「素材 → 本机」发送单个素材时，点卡片右侧「⋮ → 发送到设备」，在弹窗中选择「系统盘」或「数据盘」，再点「发送」。发送多个素材时，长按卡片进入多选，勾选素材并在页面上选择目标盘，然后点「发送」。

App 自动通过 BLE 向 Linux 查询 NAND、SD 的可用字节和分配块大小。估算按文件取整并计入暂存目录和元数据。空间不足时会弹窗提示。通过预检后才开启设备热点，一次连接逐包暂存、校验、发布，批末集中更新索引并关闭热点。暂停或失败后可只重试剩余项。

设备干员目录和缩略图由板端 [epass-operators](../buildroot-next/package/epass-operators/README.md) 提供。手机通过蓝牙读取目录元数据，可见条目再请求最长边 96 像素的 JPEG。手机按源图 SHA-256 缓存，小图可以跨连接复用。没有可用 PNG/JPEG 图标的条目显示占位图，不下载视频生成预览。

干员包的文件清单、分块导出、校验与发布由板端处理。DRM 在播放安全点读取原子替换的 `/run/epass-operators/catalog.json`。首页文件管理里直接改了素材文件后，可在「素材 → 通行证 → 重扫」重新建立索引。

### 扩列图

底栏「扩列图」直接展示设备 `/dispimg` 目录内的图片，不维护手机本地库。连接蓝牙后即可读取文件名列表与板端生成的最长边 240 像素 JPEG 缩略图（按原图 SHA-256 本地缓存），删除和刷新直接通过蓝牙完成。点右上角「＋」从相册选图，可在 9:16 裁剪框内双指缩放、拖动、旋转 90° 或切换「完整显示」补黑边，确认后输出 720 × 1280 JPEG 上传至设备（超过 64 KiB 自动使用临时 Wi-Fi）。点卡片可查看原图（含 GIF 动图预览）。

### 开机 Logo

在「设备 → 开机 Logo」导入图片后，用 [CanHub Android Image Cropper](https://github.com/CanHub/Android-Image-Cropper) 的正方形选框拖动取景、调整边角或双指缩放。可以旋转和重置。点「完成」后按原图选区生成 480 × 480 画面，点「使用全图」则等比居中并补黑边。「重新裁剪」从原图打开上一次的选区，取消不会替换原有画面。

可离线调整调色板、生成索引图预览或导出 C8 gzip。连接蓝牙后可经临时 Wi-Fi 查询设备容量、写入或恢复默认 Logo。

## iOS

在装有 Xcode 和 JDK 的 Mac 上打开 `iosApp/EPassNext.xcodeproj`。构建阶段会从本工程生成并链接 Kotlin 框架。iPhone 实机运行时需要选择自己的签名团队。本阶段可在已有 Wi-Fi 管理会话中查询 Logo 状态，其余平台功能以 Android 为先。

## 来源

Android 管理器从同一工作区的 `f1c_epass/devmanager` 迁入。投屏模块来自 `epass-remote-disp/android`。应用与系统更新共享可配置的 `manifest.json` 远端仓库。工程遵循 [GPLv3](LICENSE)，字体和编解码器保留各自的许可证。

## 系统更新与应用管理

- 「设备 → 系统更新」自动检查固件和系统组件。点「一键升级」更新固件，展开「历史版本」可降级。右上角可安装本地 ZIP 或单个 .eppk 系统包。系统包包括主界面、设备服务、远程显示、字体，以及首次向导和无线副屏入口。系统包更新安装到 NAND，移除更新后启用 ROM 副本。
- 「应用 → 应用包」只列出设备上的独立应用。已连接时自动读取，右上角 ⋮ 菜单可刷新或选择 .eppk。也可以从支持的文件管理器打开或分享 .eppk。离线时也能查看包信息并在弹窗中连接设备。
- 「应用 → 在线」和「设备 → 系统更新」默认加载 `https://epmanifest.iccmc.cc/eprv/manifest.json`。应用页可刷新软件源，系统页可重新检查更新。两页共用右上角「⋮ → 软件源」设置。自定义 HTTPS 清单验证通过后保存，点「恢复默认」再保存可切回默认源。版本下拉框可选择历史版本，降级需要确认。
- Android 管理器的安装文件使用 .apk。通行证软件包使用 .eppk，支持自行编译的免签系统和应用。系统 ZIP 用于整包 OTA，保留内置组件清单。单独升级或降级组件时，从在线清单选版或直接打开独立的 .eppk 系统包。

[全量清单 v3](https://epmanifest.iccmc.cc/eprv/manifest.json) 按每个制品声明平台、架构和应用 ABI。未连接时可以浏览在线应用。连接设备后默认选取最新兼容版，不兼容条目会标明原因并禁止安装。应用和系统组件可支持多个平台，包头通过 `epass-platform-<代号>` 标签声明。应用配置中的 `compatibility` 可按需指定 `platforms`、`arch` 和 `abi`，声明的内容须与包头一致。屏幕规格由平台确定。离线包使用相同的匹配规则。系统组件还必须能对应当前 ROM 的内置包。

设备型号来自 BMC NVS，只用于展示。更改蓝牙别名不会改变型号、平台或绑定标识。固件 ZIP 的发布清单和内置组件清单须指向同一平台，组件必须支持目标固件提供的 ABI。固件更新允许跨 ABI 切换，刷写前仍需与设备的平台和架构匹配。

打开本地文件或在线选包时，管理器在手机上解析 .eppk，检查包头、目录、文件摘要及应用配置。损坏的包直接报错。安装弹窗显示包内图标和 `appconfig.json` 提供的名称、简介、应用版本。已安装列表使用设备清单并按摘要缓存图标。系统组件使用设备提供的显示名。比较修订号和确认降级时显示完整包版本。

设备已挂载 SD 卡且应用支持时，可在弹窗里选择系统盘或 SD 卡。确认后才传输已检查的副本。下载、安装、移除和操作结果均在弹窗中显示。取消或操作结束后释放临时文件。

检查版本时通过加密蓝牙获取运行清单。安装和移除使用临时 WLAN。手机默认网络可能仍为移动数据或 VPN，已连接的热点需在实际 Wi-Fi 路由上通过设备挑战校验才能复用。临时 WLAN 由 Android 按设备授权。

确认后自动校验 ZIP 并依次写入包内全部 OTA 目标（BMC、OpenSBI、Linux 启动镜像和根文件系统），提交后请求重启。CH32 随 BMC 更新。齿轮救援时通过「⋮ → 单镜像救援」直接选择镜像。环境变量 `EPASS_TEST_RELEASE` 可指定系统 ZIP 的绝对路径，运行 `./gradlew :androidApp:testDebugUnitTest` 验证构建产物，运行 `./gradlew :androidApp:connectedDebugAndroidTest` 检查两个入口的清单与移除交互。
