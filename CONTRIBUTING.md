# 参与贡献 (Contributing to QingJian)

感谢你关注并愿意参与 **青笺记 (QingJian)** 的开发与完善！

## 开发环境要求

- **JDK 21**
- **Android SDK**（`compileSdk 36`）
- **Python 3.10+**（用于离线 OCR 资产准备与公开源码合规校验）

## 本地准备与验证

提交 Pull Request 前，请按顺序跑通以下门禁：

```bash
# 1. 准备并校验锁定版本的离线 PP-OCRv6 资产与精简原生 AAR
python scripts/prepare-ledger-build.py --abi arm64-v8a

# 2. 运行公开源码合规、许可证、密钥与 Manifest 红线安检（需 0 警告通过）
python scripts/check-public-source.py

# 3. 运行单元测试、属性测试（PBT）、合并清单检查与 Lint
./gradlew :core:test :domain:test :app:testDebugUnitTest :app:verifyMergedManifest :app:lintDebug -PledgerAbi=arm64-v8a --warning-mode=all
```

## 不可触碰的项目红线

1. **零网络权限与零高危权限**：严禁引入网络库（如 OkHttp/Retrofit）、统计 SDK、无障碍服务、通知监听服务、短信权限或 Shizuku 依赖。
2. **纯 App、零注入**：严禁写入 Magisk/KernelSU/SukiSU 系统模块或对第三方支付/银行 App 执行 Hook 注入。
3. **零删库迁移**：禁止使用 `fallbackToDestructiveMigration`；凡涉及 Room 表结构变更（当前 Room v5），必须同步导出 `app/schemas/` 并提供显式 `Migration` 及回放测试。
4. **金额精度、退款约束与测试覆盖**：所有金额均使用整数「分」（`Long`）计算；退款仅可关联同账本根支出且不得记为普通收入；修复解析规则或核心业务 Bug 时，请补充对应单元测试或 Kotest 属性测试（附脱敏回归样本）。
5. **模块边界与篇幅红线**：严守 `:core` / `:domain`（纯 JVM 零 Android 依赖）与 `:app` 分层；全仓生产 Kotlin 文件遵循 500 行软上限、650 行硬门禁（由 `scripts/check-public-source.py` 自动拦截，需 0 警告通过）。
6. **仓库卫生**：切勿提交 `*.apk`、`*.aab`、签名密钥、`local.properties`、构建缓存或含真实个人信息的样本。

## 开源协议声明

本项目采用 **GNU General Public License v3.0 only (GPL-3.0-only)** 开源协议（详见根目录 [LICENSE](LICENSE)）。向本仓库提交 Pull Request 即表示你同意所提交的贡献按本项目相同的 GPL-3.0-only 协议开源发布，且不得混入与 GPL-3.0 不兼容的闭源或未授权代码。
