# 来源与第三方许可（青笺记 / QingJian）

本项目「青笺记」（`com.evenau25.qingjian`）以 **GNU General Public License v3.0 only (GPL-3.0-only)** 开源发布，完整许可正文见仓库根目录 [LICENSE](LICENSE)。

## 上游项目归属

- **AldenHe/huayoupu-ledger（花有谱 / 逸谱记账）** — GPL-3.0-only  
  本项目的纯 Root 支付事件采集与解析内核、离线 PP-OCRv6 打包方案、精简原生 AAR 锁文件及相关识别规则移植并演化自 `AldenHe/huayoupu-ledger`。所有移植文件顶部均保留 GPL-3.0 归属声明。  
  本项目的原生 Jetpack Compose Material 3 界面、Room v1 账本数据模型、纯 JVM 领域用例层、美团/美团外卖/大众点评三平台适配器与跨 App 防双记引擎均为洁净室独立实现。

## 离线本地 OCR 与原生运行时组件

| 组件 | 用途 | 许可 / 声明 |
| --- | --- | --- |
| **PaddleOCR Android SDK & PP-OCRv6 Tiny 模型** | 本地离线文字检测与识别 | Apache-2.0；固定提交与模型 SHA-256 见 `third_party/ocr-runtime/config/upstream-lock.json`。构建适配器仅在生成副本中追加 `setCPUArenaAllocator(false)`，不修改上游原始文件。 |
| **ONNX Runtime 1.21.1 (reduced)** | 本地 ONNX 推理引擎 | MIT 及完整 `ONNX-Runtime-ThirdPartyNotices.txt`；固定构建元数据见 `third_party/ocr-runtime/config/ledger-v6-runtime-lock.json`。 |
| **OpenCV 4.12.0 (minimal)** | 本地图像预处理与变换 | Apache-2.0；内置 `libpng`、`libjpeg-turbo`、`cpufeatures` 与 `carotene` 保留各自原始许可通知。 |
| **Eigen** | ONNX Runtime 数值计算库 | MPL-2.0 及上游文件级许可；对应原始源码归档随 `third_party/ocr-runtime/sources/eigen-1d8b82b.tar.gz` 一并提供。 |
| **LLVM libc++ (Android NDK)** | C++ 原生运行时 | Apache-2.0 with LLVM Exceptions；完整声明见 `third_party/ocr-runtime/licenses/LLVM-libcxx-NOTICE.txt`。 |

原生运行时复现说明与全部第三方原始声明位于 [third_party/ocr-runtime/README.md](third_party/ocr-runtime/README.md) 与 `third_party/ocr-runtime/licenses/`，并在构建期打包至应用 `assets/licenses/` 以供离线查阅。

This software is based in part on the work of the Independent JPEG Group.

## 应用框架、语言与构建/测试依赖

| 组件 | 范围 | 许可 |
| --- | --- | --- |
| **AndroidX** (`core-ktx`, `activity-compose`, `lifecycle`, `compose-*`, `navigation-compose`, `datastore-preferences`, `room-*`) | 应用运行时 | Apache-2.0 |
| **Kotlin / Kotlinx Coroutines / Kotlinx Serialization** | 应用与纯 JVM 内核 | Apache-2.0 |
| **Gradle Wrapper** | 本地构建工具 | Apache-2.0（见 `gradle/wrapper/LICENSE`） |
| **Kotest** (`kotest-property`, `kotest-assertions-core`) | 仅单元测试与属性测试（不打包入 APK） | Apache-2.0 |
| **JUnit 4** | 仅单元测试（不打包入 APK） | Eclipse Public License 1.0 (EPL-1.0) |
| **Robolectric** | 仅本地 JVM Android 单元测试（不打包入 APK） | MIT |

## 离线与隐私声明

青笺记不集成任何网络请求库、统计分析 SDK、云同步组件、无障碍服务或 Shizuku 依赖；产物 APK 合并后的 `AndroidManifest.xml` 经自动构建门禁校验，不含任何网络、无障碍、通知监听、短信读取或全包扫描权限。
