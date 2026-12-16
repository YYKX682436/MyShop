# MyShop Android · 第三阶段 P4/P5

正式包 `aikayun.muchen.shop`，艾卡云 `1.0.1 (8)`。最低 **Android 12 / API 31**（第一阶段是 API 26）；targetSdk 保持 36，compileSdk 37。

保留 P2/P3/P6/P7 顶栏、玻璃、品牌、键盘和电脑模式。本轮接入 P4 原生文字选择及图片保存/分享，P5 系统单/多文件选择、普通 HTTPS 下载、卡密和私有附件交接。支付、定位、相机、录音和更新中心继续延期。

## 文件操作

`WebFileChooser` 在 Activity 初始化时固定注册 launcher；图片直接进入 AndroidX Photo Picker，不再弹出来源三选项；普通文件 input 进入 SAF，无处理程序时 GET_CONTENT 回退。按网页 MIME/扩展名 accept 和多选参数返回可读 `content://`，不复制、压缩或伪装文件。启动时申请备用媒体读取权限，点击图片上传仍未授权时再次申请后继续选图；兼容权限（Android 12 的权限限至 API 32、Android 13 图片权限、Android 14+ 同次申请完整/部分权限）；拒绝后仍可选择和保存，不以该权限作为上传前提。文件系统访问保持关闭。

选择器操作 ID 独立于授权 requestId，绑定 WebView、origin、viewId 和 documentId。正常后台往返保留回调和结果，Allowed 后恢复；换文档、明确撤权和销毁只结算一次取消。授权失败沿用原重试入口，不绕过授权。

`WebFileActions` 后台读写原文件；栅格图片以 IS_PENDING 事务保存到 `Pictures/aikayun`，SVG/其他文件保存到 `Download/aikayun`，失败删除未完成条目。分享用 `${applicationId}.files` 的 FileProvider，只暴露 `cache/shared/`，只读临时授权；缓存上限 128 MiB，保留新分享，24 小时后回收。公开链接使用 DownloadManager；同源带 Cookie 的链接逐跳检查 HTTPS 和 origin，跨域不转发商城 Cookie。私有业务凭据仍只由网页已有请求管理。

`WebFileBridge` 用 WebKit 1.15 的四参数 addWebMessageListener，仅向已授权的精确 HTTPS origin 顶层文档开放。每个文档有独立身份，一次一个文件；32 MiB 单文件上限、48 KiB 顺序块、写盘后回执，优先 ArrayBuffer，缺特性时分块 Base64。普通 HTTPS 下载不受 Blob 通道大小限制。网页 `lib/native-files.ts` 仅在无能力时回退浏览器；原生受理后失败/取消不会再次下载。订单仍用原 exportKeys 鉴权接口，客服/售后/供应商附件仍用原私有读取校验，不增加公开下载地址。当前顶层文档可读的 blob/data 图片支持保存分享；已 revoke 的 Blob、跨源 iframe Blob 和未适配脚本不承诺兼容。

## 授权和生命周期

保留第一阶段 `requestId / viewId / documentId`、candidate/bound 分离、严格 resolve 协议和同源策略。主文档授权有效、commit/finish 与可视回调完成后才提交绑定；写入前再检查现存绑定。onStart 同步持久化绑定，入口 singleTask 进一步收敛重复入口。清除应用数据仍可重新绑定；覆盖升级不清数据。

ComponentActivity 与一个 Compose 根宿主管理唯一 WebView 的挂载。Activity 是销毁的唯一所有者，从实际 parent 拆下后销毁。重组、菜单、顶栏显隐、授权复查遮罩不创建 WebView、不调用 loadUrl；后台复查网络失败保留原实例与输入，明确拒绝隔离销毁。普通导航无全屏开屏/进度条。返回先关菜单，再用 WebView 历史，根页面退出。分享/浏览器/复制读取当前完整 URL；显式回首页跟踪同源跳转链，最终文档成功可视提交后只清一次历史；用户其他导航、失败、后台或失效会取消。

## 玻璃、品牌和输入

固定使用 Maven Central `io.github.neoruaa.glasmio:glasmio-ui:0.1.4`，对应 `v0.1.4 / 5be4af46778c7e5fb36d6f4e74d52dbf135c3fbf`。通过公开 `rememberLayerBackdrop(onDraw)`、`glassBackdropSource`、`trackBackdropPosition`、`GlasmioBackdropProvider` 接入真实 WebView，GlassSurface/RegularSmall、GlasmioMenu/Item 提供材质、按压和菜单动画。顶栏是圆球 / 双行标题胶囊 / 圆球三块独立表面，默认 52dp 高、8dp 间隙，头像 44dp；标题 17sp、当前同源 host 12sp。字号较大时统一由 ShellDimensions 调整高度和唯一 topBarDp（默认仍为 68dp）。右球不叠第二层玻璃；菜单关闭 morph、保留锚点，在右球下方独立展开。菜单宽 224dp、48dp 行、16sp/22sp、八个按需 Material Outlined 图标、两条分隔线；可用高度扣除锚点和安全区，短屏滚动至最后一项。

真实网页继续硬件绘制；三块共用一张 0.4 倍局部采样，按实测顶栏/菜单边界加 32dp 模糊余量裁剪。网页 dirty 合并到下一次硬件绘制前，一帧至多一次，无 67ms 固定等待、无常驻帧循环，不对旧新帧插值。捕获仍在 beforeHardwareDraw → 受保护的局部软件 draw → 同一次正常硬件绘制的顺序内，避免破坏 Chromium 内部滚动命中。自己安排的 invalidate 不再标记 dirty。每帧新 Bitmap，身份/尺寸变化立即失效；普通退场的 TransitionState 与菜单 alpha 尾段保持采样许可，完全退场后停止；同一文档纯缩放和唤回请求新样本时保留有效帧，身份和尺寸变化仍失效。顶栏 ROI 固定在最终位置并覆盖入场路径，菜单屏幕坐标先转换为窗口坐标。没有新帧时三块表面使用稳定主题底色。Activity 唯一拥有生命周期/授权/遮罩/可视就绪硬门，Compose 只提供动画可见性，旧 SideEffect 无法重新开启硬门。静止不采样；DEBUG 才收集耗时和 dirty 到发布延迟，正式包没有性能文字或开关。

顶栏保留 RegularSmall，40% 面色、8dp frost、8dp/1.5dp 折射和 -0.25 光感提升，正文和头像不降低透明度；菜单沿用库原有材质。Android 12/12L 使用库内简化效果，完整折射需要 Android 13+；真机范围见交付报告。

头像与标题胶囊使用 GlassSurface 的 nativeNavigationFlex 按压回弹，点击只反馈、不导航。向上累计至少 96dp 且主页面已越过预留顶栏空间才隐藏；向下 24dp 唤回，单次轻滑不再立即收起。嵌套滚动仍按手势方向处理。

菜单通过公开 Backdrop 接口直接重放已有局部 WebView 帧，交给库的 stationary sampler 处理动画坐标，避免跨窗口重复导出整个 Activity 图层。菜单不导出未使用的子玻璃背景，alpha 回调只在可见性边沿更新状态；保留 GlasmioMenu 的原材质、折射和普通弹簧动画，不增加采样循环。最终正式包复测未证明稳定降低卡顿，仍有偶发长帧；数值和最终录屏见验收报告，动态观感待用户验收。

系统字体、原创云/卡片品牌矢量与按需 Google Material Outlined 动作图标，固定 launcher 前景/背景/单色层。MYSHOP 优先使用 resolve 品牌；EXTERNAL 从授权首页补品牌，失败用域名/默认图标。HTTPS 图标使用成熟 AndroidSVG/BitmapFactory 解码，最多 512KiB、连接/读取各 5 秒、192px 输出，旧缓存可立即显示。缓存按 canonical origin 隔离，只有匹配正式绑定才写长期缓存，品牌不能充当授权。输入页支持域名/完整 HTTPS 地址和键盘进入，错误保留输入。已绑定加载只显示缓存 64dp 图标、20sp 名称和 18dp 转圈；失败才显示错误与重试。可视确认与 overview 校正完成后放行，100ms 淡出不设最短停留，点击及滚动拦截在放行的同一重组移除。动画由 Compose 系统时长设置控制，不参与绑定判定。

## 安全区和电脑模式

主题明确关闭导航栏对比度保护；真机证实只在 decor 创建前设置 Window 属性会被默认主题重新覆盖，导致手势区出现系统浅色遮层。MyShop 手机模式 WebView 接收系统原生 insets，ComposeView 不提前消费；CSS env 处理系统栏/挖孔，WebView visualViewport 处理 IME。真机确认桌面缩放后原有 CSS safe-area 的首屏和底部避让不足，因此电脑模式用稳定原生边距处理顶部/侧边系统栏与挖孔，底部不再缩短 WebView，未处理 bottom inset 继续传给 WebView。已有网站 viewport 脚本用真实 visualViewport.width / containerWidthDp 换算 CSS 底部安全区；背景画到手势条后，按钮、导航和客服输入单独避让。原生仅将已处理的 top/side inset 置零继续传递；IME 仍只由 WebView 处理，没有额外键盘 padding。额外顶栏间距并入网站唯一 viewport 脚本，按实际 viewport CSS 宽度 / WebView dp 宽度换算，显隐不改正文布局。客服、购买区的既有 env/visualViewport 机制保留。授权外站采用稳定原生安全边距并将已处理系统 inset 置零继续传递，只有其 viewport 由原生最小兼容脚本管理。

电脑模式按绑定站点保存，复用 WebView、Cookie、历史和当前 URL。桌面 UA 保留真实 Chromium 版本；有 USER_AGENT_METADATA 时同步 mobile/platform 等信息，无特性则只降级 UA。手机与电脑 UA 都含 `AikayunShop/1.0.1`；该标记只供显示和付款设备判断，不授予身份或权限。稳定 GET 页面切换只 reload 一次；POST/未知方法或加载中拒绝切换，WebView 表单重发明确取消。MYSHOP 采用 1280 CSS px、桌面断点和双指缩放；同时按 WebView 实际物理像素宽度设置原生初始缩放，避免只变宽布局而继承手机放大倍率（整数百分比会带来约 1% 的视口取整误差）；首个可绘制文档若仍保留旧倍率，再按实际 visualViewport.width 做一次有身份检查的 zoomBy 校正，不增加重载，也不持续纠正用户后续的双指缩放，恢复手机时恢复原 UA/元数据与 device-width。初始 load 和模式切换先等待实际 WebView 宽度，overview 异步完成后才标记可交互；相同原生显示 payload 不因纯缩放重复安装或注入。

显示协议只向当前授权的精确 origin 顶层文档注入 `{version, origin, desktop, topBarDp, containerWidthDp}` 和显示事件，优先 document-start，不含尾斜杠；持久化和授权契约仍使用带斜杠 canonical origin。安全区/键盘不另造桥；文件桥独立执行上述来源和文档校验。普通浏览器继续原逻辑。

## 构建、签名和验证

AGP 9.4.1、Gradle 9.6.0、JDK 21、内置 Kotlin、Compose compiler 2.4.21、BOM 2026.09.00。直接消费发布 AAR，无需 NDK/CMake。Release 开启 R8 和资源压缩；[第三方归属](third_party/README.md) 同时打进 APK。

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
python3 apps/android/scripts/build-release.py
```

沿用应用已有的正式签名；可通过 `MYSHOP_KEYSTORE` 和 `MYSHOP_CREDENTIAL_FILE` 指定本机签名文件与密码文件。脚本读取 Gradle 版本生成唯一产物 `dist/android/aikayun-1.0.1-8-shell-release.apk`，执行 Release Lint、正式签名、签名与 16KiB ZIP 对齐校验。密码通过子进程环境传递，不入 Git，不创建密钥。P4/P5 交付报告为 `dist/android/phase3-files-acceptance.txt`，必要证据在 `dist/android/phase3-files-evidence/`。

运行设备测试前，通过 `adb devices` 确认目标设备并设置 `ANDROID_SERIAL`。

```sh
apps/android/gradlew -p apps/android :app:assembleDebug :app:assembleDebugAndroidTest :app:lintRelease
adb -s "$ANDROID_SERIAL" install -r apps/android/app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r apps/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class aikayun.muchen.shop.PhaseOneTest aikayun.muchen.shop.phase1test.test/android.test.InstrumentationTestRunner
node apps/web/scripts/test-app-display.mjs
pnpm --dir apps/web test:logic
```

P4/P5 的 `PhaseThreeTest` 使用独立 debug 包及 test APK 的只含合成文档的外部 Provider/分享接收端（不同 UID）。普通文件输入的字节回显仅在隔离表单临时允许 loopback HTTP，正式 WebView 继续禁止混合内容：

```sh
adb -s "$ANDROID_SERIAL" shell mkdir -p /sdcard/Download/phase3-files/phase3-lab /sdcard/Download/phase3-files/p3-multiple
adb -s "$ANDROID_SERIAL" push apps/android/app/src/debug/assets/file-samples/. /sdcard/Download/phase3-files/phase3-lab/
adb -s "$ANDROID_SERIAL" shell cp /sdcard/Download/phase3-files/phase3-lab/p3-test.png /sdcard/Download/phase3-files/phase3-lab/p3-test.jpg /sdcard/Download/phase3-files/p3-multiple/
# 新增目录中的文件需扫描后才会出现在设备的 Downloads 提供器中。
adb -s "$ANDROID_SERIAL" shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/phase3-files/p3-multiple/p3-test.png
adb -s "$ANDROID_SERIAL" shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Download/phase3-files/p3-multiple/p3-test.jpg
adb -s "$ANDROID_SERIAL" reverse tcp:18726 tcp:18726
python3 apps/android/scripts/files-test-server.py --receipts dist/android/phase3-files-evidence/generic-upload-receipts.jsonl
# 另一个终端（回显服务保持运行）
adb -s "$ANDROID_SERIAL" shell content query --uri content://aikayun.muchen.shop.phase1test.test.chooser/selected
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class aikayun.muchen.shop.PhaseThreeTest aikayun.muchen.shop.phase1test.test/android.test.InstrumentationTestRunner
```

权限提示重跑前只重置隔离包的 user-set/user-fixed 标志；其他 Android 版本的选择器文字和文件布局可能需要调整测试导航。真实文件选择、元数据/字节比对与结果注入的授权时序断言分别记录，不将后者冒充系统选择器返回的完整业务验证。结束后停止回显服务、移除 reverse、卸载两个测试包并清理手机的合成文件。

debug 使用独立 `aikayun.muchen.shop.phase1test`，fixture Activity 和实际网站 viewport 测试资产仅在 debug。显式指定测试类避免旧 SDK runner 扫描全部 Compose 依赖。保留第一阶段所有授权/旧回调/失败/超时/存储断言；手工回调测试只证明状态隔离，不冒充真实网络。新增实际 WebView 采样、静止停止、可见输入错误、绑定竞争、真实点击后的模式/历史/剪贴板、POST 不重发、旋转重启和实际 PNG/SVG 读取测试。没有生产登录/外站授权/撤权条件的项目继续 NOT_VERIFIED。

网页实际变更通过仓库唯一入口 `bash scripts/release-production.sh` 发布；Android 自身不需服务器部署。最终正式包用 `adb -s "$ANDROID_SERIAL" install -r`，不卸载正式包。

DEBUG 包另有受 DUMP 权限保护的时间线导出器，以及只连接本机隔离后端、加载真实构建底栏的 DesktopTouchFixtureActivity。DEBUG A/B 仅暂停新的软件采样并保留已有图像，不改变 UA、布局或输入；正式包不包含这些入口。网页触屏拖动容差按真实 visualViewport.scale 冻结换算，起点取实际按下位置；底栏目标提交即结束 pending intent。viewport 脚本在同一 MutationObserver 检查点同步 React/Next 管理的 meta 内容，不删除其节点，不留一帧默认 device-width 导致的桌面缩放跳变。玻璃 Canvas/FBO 的 DPR 跟随实际屏幕显示比例，普通手机布局保持原分辨率。

2026-11-29 小修：输入页去掉外层卡片/边框/阴影；菜单关闭即移除旧弹层以避免快速连点被拦截。此轮按要求只构建签名安装，不运行功能测试，由用户验收。

发布前小优化（versionCode 8）：Cookie 持久化在独立后台线程按顺序执行，页面放行与退后台不再等待同步写盘，销毁时排空已提交任务；文件操作目录在其后台工作线程首次使用时初始化。保留 WebView/Cookie/绑定数据及原缓存容量与回收策略。未对启动耗时作量化承诺。
