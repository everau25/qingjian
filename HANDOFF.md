# 青笺记（QingJian）项目交接文档

> **文档日期**：2026-12-17  
> **Git 仓库**：`d:\Auagy\Automated_Bookkeeping\qingjian`（远端 `https://github.com/everau25/qingjian.git`，分支 `main`）  
> **目标用途**：供本工作区**另起新对话**或新接手 Agent 零上下文冷启动，无缝继续调试、修复真机 Bug、迭代新功能与发版。

---

## 1. 应用身份与不可违背的红线

| 维度 | 当前约定与事实 |
|---|---|
| **双轨应用身份** | **正式版**：「青笺记」`com.evenau25.qingjian`（`v1.0.1`，`versionCode = 2`，主力自用）<br>**彩排版**：「青笺记 Dev」`com.evenau25.qingjian.debug`（右下角 `DEV` 图标角标，同机共存，用于未来改版先试后升）<br>与旧版「逸谱记账」`com.evenau25.ledger` 三包和平共存。 |
| **目标真机** | OnePlus 15T（`PLZ110`，`arm64-v8a`，Android 16 / API 36，ColorOS 16.1，SukiSU-Ultra Root）。 |
| **安全与隐私红线** | 1. **纯 App 形态**：严禁制作或刷入任何 SukiSU/Magisk 模块到 `/data/adb/modules`。<br>2. **零注入**：严禁对任何支付/银行 App 使用 Xposed/LSPosed Hook（保护 TEE/StrongBox/指纹支付绿锁）。<br>3. **100% 离线零网权**：合并后 `AndroidManifest.xml` 严禁出现 `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`BIND_ACCESSIBILITY_SERVICE`、`BIND_NOTIFICATION_LISTENER_SERVICE`、`Shizuku`、`READ_SMS`、`QUERY_ALL_PACKAGES`、`USE_EXACT_ALARM`（由 `:app:verifyMergedManifest` 与 `check-public-source.py` 双重拦截）。<br>4. **不触碰无障碍与 Root 管理器数据库**：`RootPrivilegeManager` 仅执行自包作用域命令，绝不读写系统无障碍设置或 SukiSU/HMA 配置。<br>5. **开源与洁净室合规**：完整保留根目录未修改 GPL-3.0 `LICENSE`（SHA-256 `c7a7e34f...`）与 `NOTICE.md`（归属 `AldenHe/huayoupu-ledger` 及 OCR 依赖）；严禁引用或复制工作区同级未开源参考目录任何代码。 |
| **长期可维护红线** | 1. **零删库**：源码严禁出现破坏性降级迁移调用；升级数据库或 `versionCode` 前由 `PreUpgradeDbGuard` 自动冷备旧 `qingjian.db` 快照（滚动保留 5 份）；误装旧包拦截拒启、绝不清空账单；每次改表必须导出 `app/schemas/.../N.json` 并补显式 `Migration` 与回放测试。<br>2. **Every Fixed Bug → PBT**：**每修复一个新 Bug，必须先补齐对应 Kotest 属性测试并把失败样本钉入 `withEdgecases(...)`**，跑通 1,500 轮随机压测再出包。<br>3. **模块与篇幅红线**：严守 4 模块分层，`:app` 单个 Kotlin 文件软上限 500 行、硬门禁 650 行（当前最大 479 行），全仓保持 0 Kotlin/Gradle 警告、0 Lint Error。 |

---

## 2. 本机工具链、仓库外密钥与最新发版产物

| 组件 | 路径 / 参数 | 说明 |
|---|---|---|
| **JDK 21** | `D:\Android\jdk-21` | Temurin JDK 21（勿改动 `jdk-17`） |
| **Android SDK** | `D:\Android\Sdk` | `platforms\android-36` + `build-tools\35.0.0` |
| **Gradle 缓存** | `D:\Android\.gradle` | Gradle 8.11.1；已预热全部 Maven 缓存，日常可 `--offline` 构建 |
| **Python** | `D:\Python\python.exe` | 用于离线 OCR 资产准备与公开源码安检（**零 Node.js 依赖**） |
| **ADB（唯一指定）** | `C:\Android\platform-tools\adb.exe` | **严禁混用** `D:\Android\Sdk\platform-tools\adb.exe`；**严禁执行 `adb install -r`**（ColorOS 16 会永久卡死），永远只用 `adb push` 到 `/sdcard/Download/` + `sha256sum` + 手机手动点装 |
| **正式签名库（仓库外）** | `D:\Android\keystores\evenau25-qingjian-release.p12`<br>`D:\Android\keystores\evenau25-qingjian-signing.json` | PKCS12 / RSA 4096 / alias `qingjian-release` / v3 证书 SHA-256：<br>`d9544f465b95f9c6012fb3dad6c1d3f9784c332ebab8a6f55b09239cedf6e186`<br>**严禁拷贝进仓库目录** |
| **R8 混淆映射归档** | `D:\Android\releases\qingjian\v1.0.1-code2\mapping.txt`（旧版 `v1.0.0-code1` 保留同目录） | 用于把用户发来的「崩溃黑匣子」堆栈反混淆回精确源码行号 |
| **最新正式版 APK** | `qingjian\dist\QingJian-arm64-v8a.apk` | `v1.0.1` (code 2)，**23.82 MiB**（≤ 28 MiB），16KB 对齐 + 验签通过<br>SHA-256：`79e1d1f0414ba11696be527aca1bef3670836f126bb8a39f136cb271a49c1fde` |
| **最新彩排版 APK** | `qingjian\dist\QingJian-Dev-debug.apk` | `v1.0.0-dev` (code 1)，83.30 MiB<br>SHA-256：`08d3b4e190686b6acffa56cb6f876899a9143c0dcd1ba29358b986147d4110d8` |

---

## 3. 4 模块架构与关键文件地图

```text
qingjian/
├── core/                               # 纯 JVM 核心（47 生产文件 + 24 PBT 套件 / 79 测试 + shared testFixtures）
│   └── src/main/kotlin/com/evenau25/qingjian/core/
│       ├── platforms/                  # 11 个插件化独立支付平台规则（美团收银台直认 + 外卖结果页 + 拼多多多金额隔离）
│       │   ├── PaymentPlatformRule.kt / PaymentPlatformRegistry.kt / MeituanFamilySupport.kt
│       │   ├── WechatPlatformRule.kt / AlipayPlatformRule.kt / TaobaoPlatformRule.kt
│       │   ├── MeituanPlatformRule.kt / MeituanWaimaiPlatformRule.kt / DianpingPlatformRule.kt
│       │   └── PddPlatformRule.kt / JdPlatformRule.kt / DouyinPlatformRule.kt / DouyinMallPlatformRule.kt / AbcBankPlatformRule.kt
│       ├── bank/                       # 15 银行/短信动账通知解析 + 4 位尾号与卡种提取（支出+入账、严滤验证码/广告）
│       ├── CrossAppDedupCoordinator.kt # 美团/外卖/点评/淘宝 ⇄ 微信/支付宝 + 银行通知 ⇄ 屏幕识别 120s 双向去重合并
│       ├── CapturePrivacy.kt / OcrLineGeometry.kt / OcrTextLexicon.kt / PaymentPageDetector.kt / LocalOcrBillParser.kt
│       └── bookkeeping/                # 纯 Long 分数学、BigDecimal 计算器、42 格月历、周期推进、5 格式 CSV & 明文 JSON 编解码
├── domain/                             # 纯 JVM 业务用例与端口（17 生产文件 + 9 PBT 套件 / 30 测试）
│   └── src/main/kotlin/com/evenau25/qingjian/domain/
│       ├── model/ & port/              # 1:1 Room 领域模型 + 仓储端口 + 两阶段 CaptureLedgerPort
│       └── usecase/                    # CommitTransaction / ReconcileAccount / ComputeStats / RunRecurring / ImportBills / BackupRestore / AppLock / CapturePipeline(含尾号分卡与银行通知静默合并) / RootHealthStateMachine
├── .tools/ocr-ab/sdk/ (:paddle-ocr-sdk)# 离线 PP-OCRv6 Tiny + 16KB 对齐精简 ONNX Runtime 1.21.1 & OpenCV 4.12.0
├── third_party/ocr-runtime/            # 离线锁定 AAR、SHA-256 锁文件、协议文本与 Eigen 源码
├── app/                                # 薄 Android 壳（116 生产文件 + 18 PBT/门禁套件 / 66 测试，全文件 ≤ 485 行）
│   ├── schemas/.../QingJianDatabase/1.json  # Room v1 导出 Schema（13 表）
│   └── src/main/java/com/evenau25/qingjian/
│       ├── QingJianApp.kt / MainActivity.kt # 纯 ComponentActivity + 原生 BiometricPrompt + onTrimMemory(>=40)
│       ├── root/                       # UID-0 logcat(含冷启动同步镜像与假死自愈)、银行通知监听(dumpsys --noredact 零敏感权限)、ColorOS 16 保活、内存截屏、摇一摇、QS 磁贴、罢工哨兵、开机 8.5s 恢复
│       ├── ocr/                        # LocalInferenceGate 12s 温引擎池 + 30s/16 条单次消费缓存
│       ├── capture/                    # PaymentVisits、PaymentRecognitionQueue、CaptureProcessor(含银行通知直通)、API 36 PROMOTED_ONGOING 实况通知
│       ├── data/                       # Room v1（13 表）、PreUpgradeDbGuard（5 份快照+降级拦截）、DataStore + 同步冷启镜像、DatabaseSeeder
│       ├── alarm/                      # 纯 AlarmManager（零 WorkManager）：周期记账与每日提醒
│       ├── diag/                       # CrashBlackboxHandler + DiagnosticBundleExporter(平时 100% Zero-PII) + ManualDebugRecorder(手动调试录制与可选去敏文本)
│       └── ui/                         # 洁净室「温润纸感 · 翡翠墨绿」Compose M3（含可拖动迷你调试浮标与银行通知监听矩阵）
└── scripts/
    ├── check-public-source.py          # GPL/密钥/Manifest红线/单文件行数/零非法引用安检
    ├── init-release-keystore.ps1       # 仓库外独立签名库初始化
    └── build-release.ps1               # 一键安检 -> 1500 轮随机 PBT -> Lint -> ≤28MiB Release -> 16KB 对齐签名 -> 归档 mapping.txt
```

---

## 4. 常用开发、测试、发版与真机排障命令（Windows PowerShell 5.1）

> **注意**：Windows PowerShell 5.1 严禁使用 `&&`/`||`（改用 `;` 并检查 `$LASTEXITCODE`）；传入 Gradle 的 `-D` 参数必须加双引号（如 `"-Dpbt.iterations=500"`）。

```powershell
# 公共环境变量（每次新会话设置）
$env:JAVA_HOME = "D:\Android\jdk-21"
$env:ANDROID_HOME = "D:\Android\Sdk"
$env:GRADLE_USER_HOME = "D:\Android\.gradle"
$env:PATH = "D:\Android\jdk-21\bin;D:\Python;$env:PATH"

# 1) 源码合规与红线安检
& "D:\Python\python.exe" "d:\Auagy\Automated_Bookkeeping\qingjian\scripts\check-public-source.py"

# 2) 日常极速门禁（175 项属性测试确定性 150 轮 + 合并 Manifest + Lint，离线可跑）
& "d:\Auagy\Automated_Bookkeeping\qingjian\gradlew.bat" -p "d:\Auagy\Automated_Bookkeeping\qingjian" :core:test :domain:test :app:testDebugUnitTest :app:verifyMergedManifest :app:lintDebug -PledgerAbi=arm64-v8a -PledgerPython="D:\Python\python.exe" --warning-mode=all --offline

# 3) 完整发版流水线（1,500 轮随机 PBT + ≤28MiB + 16KB 对齐 + 签名验签 + 归档 mapping.txt）
powershell -NoProfile -ExecutionPolicy Bypass -File "d:\Auagy\Automated_Bookkeeping\qingjian\scripts\build-release.ps1" `
  -PbtIterations 1500 -PbtSeed "random" -MaxApkSizeMb 28 `
  -SigningConfigPath "D:\Android\keystores\evenau25-qingjian-signing.json" `
  -MappingArchiveDir "D:\Android\releases\qingjian" `
  -JavaHome "D:\Android\jdk-21" -AndroidHome "D:\Android\Sdk" `
  -GradleUserHome "D:\Android\.gradle" -PythonExe "D:\Python\python.exe"

# 4) 仅构建彩排版 Dev Debug APK（先试后升）
& "d:\Auagy\Automated_Bookkeeping\qingjian\gradlew.bat" -p "d:\Auagy\Automated_Bookkeeping\qingjian" :app:assembleDebug -PledgerAbi=arm64-v8a -PledgerPython="D:\Python\python.exe" --warning-mode=all --offline

# 5) 推送到一加 15T（严禁 adb install -r）
& "C:\Android\platform-tools\adb.exe" push "d:\Auagy\Automated_Bookkeeping\qingjian\dist\QingJian-arm64-v8a.apk" "/sdcard/Download/QingJian-arm64-v8a.apk"
& "C:\Android\platform-tools\adb.exe" shell sha256sum "/sdcard/Download/QingJian-arm64-v8a.apk"
```

---

## 5. 新对话接手排障速查（用户发来反馈怎么修）

1. **收到用户的「脱敏诊断包 JSON」**（漏记 / 误记 / 美团·微信·支付宝新页面）：
   - 聚焦 `recentTrace` 与 `diagnosticEvents` 中的 `packageName`、`activity`、`decision`、`detectReason`、`cleanLines`；
   - 仅修改 `core/.../platforms/<对应平台>PlatformRule.kt`（或 `CrossAppDedupCoordinator.kt`），绝不污染其他 10 个平台；
   - 先在对应 `*PropertyTest.kt` 中补齐失败属性与 `withEdgecases(...)`，再修复生产代码。
2. **收到用户的「崩溃黑匣子堆栈」**（正式版闪退）：
   - 对照 `D:\Android\releases\qingjian\v<ver>-code<code>\mapping.txt`（可用 Android SDK `retrace` 或脚本反混淆）还原精确源码行号；
   - 修复后补属性测试，递增 `versionCode` / `versionName` 发新包（若改表必须同时新增 `RoomMigrations` 与回放测试）。
3. **手机已连接 USB 需要现场查日志**：
   - 使用唯一指定 `C:\Android\platform-tools\adb.exe` 拉取实时 `logcat` 或检查 `dumpsys activity services com.evenau25.qingjian`，勿动 `D:\Android\Sdk\platform-tools\adb.exe`。
4. **开发偏好与产品边界**：
   - 用户不懂自行搭建与命令行，全流程由 Agent 完成编译、测试、安检、推送并告知用户在手机端手动点装；
   - 视觉保持「温润纸感 · 翡翠墨绿」克制极简风，不加联网/云端/AI/加密锁机备份/无障碍/Shizuku；备份保持纯手动明文 JSON 与 UTF-8 BOM CSV。
