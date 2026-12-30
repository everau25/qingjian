<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="108" height="108" alt="青笺记图标" />

# 青笺记 (QingJian)

**极简本地离线 · 零网络权限 · 零无障碍 · 纯 Root 自动记账 Android 应用**

[![License: GPL v3](https://img.shields.io/badge/License-GPL--3.0-1A7F72?style=flat-square)](LICENSE)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](gradle/libs.versions.toml)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose%20M3-255046?style=flat-square&logo=jetpackcompose&logoColor=white)](app/build.gradle.kts)
[![Android](https://img.shields.io/badge/Android-11%20~%2016%20(API%2030--36)-3DDC84?style=flat-square&logo=android&logoColor=white)](#安装与快速开始)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a%20%C2%B7%2016KB%20Aligned-0F5C53?style=flat-square)](#安装与快速开始)
[![Privacy](https://img.shields.io/badge/Network-Zero%20INTERNET%20Permission-0B2121?style=flat-square)](#隐私与安全红线)

[核心特性](#核心特性) · [支持渠道](#支持的自动识别渠道) · [隐私与安全](#隐私与安全红线) · [安装与开始](#安装与快速开始) · [从源码构建](#从源码构建) · [架构与技术栈](#项目架构与技术栈) · [常见问题](#常见问题) · [License](#license)

</div>

---

## 简介

**青笺记（`com.evenau25.qingjian`）** 是一款专为注重隐私与可控性的 Android 用户打造的本地优先记账应用。它完全在端侧运行离线 OCR 与规则解析引擎，**不申请任何网络权限、不开启无障碍服务、不注入或 Hook 第三方支付/银行应用**，将全部账本数据牢牢留在你的设备本地。

> [!NOTE]
> 纯手动记账、账单导入导出、资产对账与统计图表**无需 Root**；仅「自动识别支付页面与动账通知」需要已获取 Root 权限的设备（如 SukiSU-Ultra / KernelSU / Magisk）。

---

## 核心特性

| 维度 | 核心能力 |
| --- | --- |
| **纯 Root 自动记账** | 基于自包作用域 UID-0 `logcat` 事件流（息屏零定时唤醒）、常驻交互式 `su` 通道（空闲 60s 自毁）与纯 RAM 裸帧 `screencap` 捕捉支付结果页；零无障碍、零 Hook、零 Magisk/SukiSU 系统模块。 |
| **动账与退款通知直通** | 通过 UID-0 Shell 侧早停裁剪解析支付宝（含退款提醒）、云闪付、21 家主流银行及通用 `【XX银行】` 短信动账提醒，以及京东/拼多多退款成功通知（Shell 侧关键词强裁剪零唤醒），无需 `READ_SMS` 或 `BIND_NOTIFICATION_LISTENER_SERVICE`。 |
| **端侧离线 OCR 与记忆** | 内置锁定版本 PP-OCRv6 Tiny、精简版 ONNX Runtime 1.21.1 与极简 OpenCV 4.12.0（`arm64-v8a`，16KB 页对齐），搭配 12s 温引擎池、离线中文消费词典与「商户 → 分类 / 账户」静默学习引擎。 |
| **防双记、优惠核销与互转** | 支持全渠道满减/立减优惠提取与 30s 显式锚定实付核销；120s 跨 App（电商/外卖 ⇄ 微信/支付宝）、跨来源（截屏 ⇄ 通知）及电商/钱包 ⇄ 银行卡双路退款静默去重；自动识别卡尾号与花呗/余额宝/白条等子渠道；5 分钟异账户同额一出一入自动合并为转账。 |
| **温润纸感日常记账** | Jetpack Compose Material 3 浅/深色主题与手绘风分类/账户图标；支持多账本、资产与负债对账、42 格月历、周/月/年统计图表、周预算与自定义月预算起算日、`AlarmManager` 周期记账、待核对确认入账、左滑显式操作防误删 + 30 天账单回收站及关联原支出的退款净支出统计。 |
| **实时反馈与隐私保护** | 可配置倒计时悬浮确认卡片（截屏自动避让不打断编辑）、Android 16 实况通知（`PROMOTED_ONGOING`）、隐私金额遮罩与冷启动生物识别 / PIN 应用锁。 |
| **开放的数据主权** | 支持本地明文全量 JSON 备份与预览后原子恢复（无账号绑定、无专有格式锁死）；支持 UTF-8 BOM CSV 导出（保留退款关联与复核状态），以及青笺记 / 微信（含新版 `.xlsx`） / 支付宝 / 钱迹 V10 账单导入与按批次原子撤销。 |
| **离线排障黑匣子** | 内置崩溃黑匣子、默认严格零 PII 的脱敏诊断包导出与手动调试录制浮标，方便离线定位识别问题而不泄露个人账单隐私。 |

---

## 支持的自动识别渠道

### 支付应用屏幕离线 OCR 识别（11 个）

| 类别 | 支持应用 |
| --- | --- |
| **综合支付** | 微信、支付宝 |
| **外卖与本地生活** | 美团、美团外卖、大众点评 |
| **电商与内容消费** | 淘宝、拼多多、京东、抖音、抖音商城 |
| **手机银行** | 中国农业银行 |

### 银行、钱包、电商退款与短信通知识别（26 个默认源 + 微信选配）

- **默认启用**：支付宝动账与退款提醒、云闪付、21 家主流银行 App、系统短信动账通知（内置通用 `【XX银行】` 地方银行短信兜底，自动过滤验证码与营销推广），以及京东/拼多多退款成功通知（Shell 侧仅放行退款完成关键词，普通营销与物流推送绝不唤醒应用）。
- **可选开启（默认关闭）**：微信支付通知（需在微信开启「通知显示消息详情」；普通聊天正文在 Shell 侧白名单直接拦截，绝不进入 App 内存，并叠加 1.5s 群聊防抖）。

<details>
<summary>展开查看 21 家默认适配银行及短信兜底清单</summary>

中国农业银行、中国工商银行、中国建设银行、中国银行、交通银行、招商银行、中国邮政储蓄银行、中信银行、浦发银行、兴业银行、中国光大银行、中国民生银行、平安银行、广发银行、华夏银行、北京银行、上海银行、宁波银行、江苏银行、浙商银行、微众银行，以及通用 `【XX银行】` 城商行/农商行短信格式。

</details>

---

## 隐私与安全红线

本项目通过公开源码审计脚本（[`scripts/check-public-source.py`](scripts/check-public-source.py)）与 Gradle 合并清单门禁（`:app:verifyMergedManifest`）在每次构建时自动强制校验以下红线：

1. **零网络与高危权限**：合并后的 `AndroidManifest.xml` 严禁包含 `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`BIND_ACCESSIBILITY_SERVICE`、`BIND_NOTIFICATION_LISTENER_SERVICE`、`READ_SMS`、`RECEIVE_SMS`、`QUERY_ALL_PACKAGES`、`USE_EXACT_ALARM`。
2. **纯 App、零注入**：不向 `/data/adb/modules` 写入任何系统模块，不对支付/银行 App 执行 Xposed/LSPosed Hook 或进程注入，不触碰系统无障碍配置。
3. **零删库与数据保全**：源码严禁破坏性数据库降级迁移（`fallbackToDestructiveMigration`）；升级数据库 Schema（当前 Room v5）前由 `PreUpgradeDbGuard` 自动冷备快照（滚动保留 5 份），误装旧版本时直接只读拒启保护账单数据；删账先入 30 天独立回收站，首页左滑仅展开显式操作按钮。
4. **敏感页面零采集**：密码键盘、生物识别与系统认证界面在截屏前直接跳过，不留存任何截图或 OCR 文本。

更多安全策略与漏洞反馈方式见 [SECURITY.md](SECURITY.md)。

---

## 安装与快速开始

### 环境要求

- **系统版本**：Android 11 ~ Android 16（API 30 ~ 36），重点适配 Android 16
- **设备架构**：`arm64-v8a`（已做 16KB 页对齐）
- **Root 权限**：仅自动记账需要（SukiSU-Ultra / KernelSU / Magisk）；纯手动记账无需 Root

### 安装步骤

1. 前往 [**GitHub Releases**](https://github.com/everau25/qingjian/releases) 下载 `QingJian-arm64-v8a.apk` 及同版本 `QingJian-arm64-v8a.apk.sha256`（或按下方步骤从源码自行编译）。
2. 核对 APK 的 SHA-256 摘要无误后在设备端安装；从旧版正式版覆盖升级时会自动冷备数据库并执行 `v1 → v2 → v3 → v4 → v5` 显式迁移，历史账单完整保留。
3. 启用自动记账：进入 **我的 → 纯 Root 自动记账中心**，点击「一键检测并启用 Root 守卫」，在超级用户管理器中授权「青笺记」即可自动完成自包悬浮窗、电池优化白名单与通知权限配置。

---

## 项目架构与技术栈

采用 4 模块严格分层架构，全部财务数学、支付规则解析与核心业务用例均位于零 Android 依赖的纯 JVM 模块中，支持高速属性测试（Kotest Property-Based Testing）：

```text
qingjian/
├── core/                      # 纯 JVM：分制财务数学、11 平台 OCR 解析、26+1 源动账/退款通知解析、跨 App 去重、优惠提取、CSV/XLSX/JSON 编解码
├── domain/                    # 纯 JVM：领域模型、仓储端口、记账/对账/统计/预算/周期/导入/回收站/备份/应用锁/捕获管道用例
├── app/                       # 薄 Android 壳：Compose M3 界面、Room v5、UID-0 Root 守卫、离线 OCR 调度、诊断黑匣子
├── third_party/ocr-runtime/   # 锁定 arm64-v8a 精简原生 AAR、SHA-256 锁文件、第三方许可声明与 Eigen 源码归档
└── scripts/                   # 离线 OCR 资产准备、公开源码合规安检与发布签名流水线
```

| 类别 | 技术选型 |
| --- | --- |
| **语言与并发** | Kotlin 2.1 · Kotlinx Coroutines · Kotlinx Serialization |
| **UI 框架** | Jetpack Compose · Material 3 · Navigation Compose |
| **本地持久化** | Room 2.7（显式迁移 + Schema 导出）· DataStore Preferences |
| **端侧 OCR** | PaddleOCR V6 Tiny · ONNX Runtime 1.21.1（精简）· OpenCV 4.12.0（极简） |
| **测试与门禁** | Kotest Property-Based Testing · JUnit 4 · Robolectric · Android Lint |

---

## 从源码构建

### 依赖环境

- **JDK 21**（推荐 Eclipse Temurin JDK 21）
- **Android SDK**（`compileSdk 36` 及对应 `build-tools`）
- **Python 3.10+**（纯 Python 标准库脚本，**零 Node.js 依赖**）

### 构建与验证步骤

```bash
# 1. 克隆仓库
git clone https://github.com/everau25/qingjian.git
cd qingjian

# 2. 拉取并校验锁定版本的离线 PP-OCRv6 SDK、模型与 arm64-v8a 精简原生 AAR（首次联网，之后可加 --offline）
python scripts/prepare-ledger-build.py --abi arm64-v8a

# 3. 运行公开源码合规与红线安检（GPL-3.0 / NOTICE / 密钥 / Manifest / 文件行数）
python scripts/check-public-source.py

# 4. 运行全量单元测试、属性测试（PBT）、合并 Manifest 校验与 Lint
./gradlew :core:test :domain:test :app:testDebugUnitTest :app:verifyMergedManifest :app:lintDebug -PledgerAbi=arm64-v8a --warning-mode=all

# 5. 构建未签名 Release APK
./gradlew :app:assembleRelease -PledgerAbi=arm64-v8a --warning-mode=all
```

> [!TIP]
> 在 Windows PowerShell 环境下可将 `./gradlew` 替换为 `.\gradlew.bat`。如需正式签名发版，请先通过 [`scripts/init-release-keystore.ps1`](scripts/init-release-keystore.ps1) 在**仓库目录之外**创建 PKCS12 密钥库，再通过 [`scripts/build-release.ps1`](scripts/build-release.ps1) 完成 16KB `zipalign` 对齐、v3 签名验签与 `mapping.txt` 归档。

---

## 常见问题

<details>
<summary>没有 Root 可以使用青笺记吗？</summary>

可以。你可以离线使用全部手动记账、多账本管理、资产与负债对账、周期记账、预算统计、明文 JSON 备份及微信/支付宝/钱迹 CSV 导入导出功能；仅自动记账守卫需要 Root 权限。

</details>

<details>
<summary>为什么选择纯 Root 方案，而不使用无障碍服务或 Xposed / LSPosed Hook？</summary>

无障碍服务容易被系统杀后台且权限面过大；Hook 注入银行或支付 App 可能触发风控或影响指纹支付安全状态。青笺记仅通过自包作用域的 UID-0 命令监听前台事件与读取动账通知，不修改任何系统文件，也不注入第三方进程。

</details>

<details>
<summary>账单数据存储在哪里？会上传云端吗？</summary>

全部账单仅存储在应用私有目录的本地 SQLite（Room）数据库中。应用不含 `INTERNET` 权限，在系统层面就不具备联网能力；随时可导出明文 JSON 或 UTF-8 BOM CSV 自行迁移或备份。

</details>

---

## 参与贡献与反馈

欢迎提交 Issue 报告识别适配问题、功能建议，或发起 Pull Request 共同完善青笺记。提交前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md)；反馈自动识别问题时，推荐优先使用应用内置的**零 PII 脱敏诊断包**，切勿在公开 Issue 中直接粘贴真实姓名、银行卡号或账单截图原图。

---

## 致谢与上游归属

- 纯 Root 支付事件采集、离线 PP-OCRv6 打包方案与部分识别规则移植并演化自 [**AldenHe/huayoupu-ledger**](https://github.com/AldenHe/huayoupu-ledger)（GPL-3.0-only）；原生 Jetpack Compose Material 3 界面、Room 账本数据模型、纯 JVM 领域用例层、美团系三平台适配器与跨 App 防双记引擎均为洁净室独立实现。
- 完整的上游归属、第三方许可及原生运行时复现说明见 [NOTICE.md](NOTICE.md) 与 [third_party/ocr-runtime/README.md](third_party/ocr-runtime/README.md)。

---

## License

Copyright (C) 2026 everau25

本项目采用 **GNU General Public License v3.0 only (GPL-3.0-only)** 开源协议发布。你可以依照该协议的条款自由使用、修改与再分发本项目；完整许可正文见仓库根目录 [LICENSE](LICENSE)。
