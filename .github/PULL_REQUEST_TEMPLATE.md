## 变更说明

<!-- 请简明说明本次 PR 解决的问题或新增的能力 -->

## 关联 Issue

Closes #

## 提交前自查

- [ ] 已运行 `python scripts/check-public-source.py` 且 0 警告通过
- [ ] 已运行单元测试与合并清单校验（`./gradlew :core:test :domain:test :app:testDebugUnitTest :app:verifyMergedManifest :app:lintDebug -PledgerAbi=arm64-v8a`）
- [ ] 未引入任何网络权限、高危权限、闭源依赖或本机绝对路径
- [ ] 如涉及 Room 数据库表结构改动，已导出最新 Schema 并补充显式迁移与回放测试
- [ ] 确认本次贡献遵循本项目 [GPL-3.0](LICENSE) 开源协议
