# 安全与隐私策略 (Security Policy)

## 安全与离线承诺

**青笺记 (QingJian)** 坚持 100% 本地离线设计：

- 合并后的 `AndroidManifest.xml` 不含 `INTERNET`、`ACCESS_NETWORK_STATE`、`READ_SMS`、`BIND_ACCESSIBILITY_SERVICE`、`BIND_NOTIFICATION_LISTENER_SERVICE`、`QUERY_ALL_PACKAGES` 等高危权限，并由构建门禁自动强制校验。
- 所有账单数据仅保存在本机应用私有数据库，不向任何外部服务器上传账单、截图或 OCR 文本。
- 密码键盘、生物识别与系统认证页面严格跳过截屏采集。

## 报告安全漏洞

如果你发现了可能影响用户账单安全、应用锁机制、备份恢复完整性或 Root 命令边界的安全问题：

1. **请勿**在公开 Issue 中直接贴出包含真实姓名、手机号、银行卡号、交易单号或未脱敏截图的日志。
2. 建议优先使用 GitHub 仓库的 **Security Advisories（私密漏洞报告）** 功能提交详情，或在脱敏复现步骤后通过 Issue 联系维护者。
3. 报告中请尽量包含：受影响的青笺记版本号、Android 版本、最小复现步骤及可能影响范围。
