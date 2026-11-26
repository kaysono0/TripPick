# Contributing to TripPick

感谢你关注 **TripPick（拾途）**！非常欢迎提交 Bug 反馈、机型兼容报告、多语言翻译或代码改进。

## 贡献前须知（核心产品边界）

任何代码改动都请遵守以下不可破坏的产品原则：

1. **核心功能必须 100% 本地离线**：禁止引入强制联网、账号体系或上传照片/人脸/路径的逻辑。
2. **推荐 ≠ 删除授权**：AI 只能高亮推荐或辅助勾选，永远不得绕过「待删除」暂存与系统确认弹窗直接删除原件。
3. **保护特殊格式**：未验证的动态照片、RAW 及复合格式必须保持受保护状态。
4. **隐私与安全**：请勿在 Issue、PR 或提交历史中附带个人真实照片、设备序列号、密钥文件（`keystore.properties` / `*.jks`）或本机绝对路径。

## 开发与验证流程

1. Fork 本仓库并创建功能分支：
   ```bash
   git checkout -b feat/your-feature
   ```
2. 使用 JDK 17 与 Android SDK 35 本地验证：
   ```bash
   ./gradlew :app:testDebugUnitTest :app:assembleDebug
   ```
3. 提交代码时建议遵循 Conventional Commits 格式（如 `feat(ui): ...`、`fix(analysis): ...`、`docs: ...`）。
4. 发起 Pull Request，简要说明改动动机、验证方式以及（如涉及 UI）修改前后截图（请使用无版权测试图，避免真实私人照片）。

## 特别欢迎的贡献方向

- 🌐 **多语言翻译**：补充 `values-en/strings.xml` 等国际化文案。
- 📱 **多机型兼容**：测试不同品牌 Android / HarmonyOS 机型的动态照片识别、HEIF 解码与系统删除弹窗行为。
- ⚡ **端侧性能优化**：进一步降低大模型推理耗时与峰值内存占用。
- 📦 **FOSS 构建变体**：拆分彻底不含可选诊断 SDK 与 `INTERNET` 权限的纯离线变体。
