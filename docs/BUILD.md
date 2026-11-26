# 本地构建与复现指南

## 环境要求

- **JDK 17**
- **Android SDK**：`compileSdk = 35`、`targetSdk = 35`、`minSdk = 30`（Android 11+）
- **目标 ABI**：默认仅打包 `arm64-v8a`（见 `app/build.gradle.kts`）

## 1. Debug 构建与单元测试（零密钥）

无需任何 API Key 或签名配置：

```bash
git clone https://github.com/<your-username>/TripPick.git
cd TripPick

./gradlew :app:testDebugUnitTest :app:assembleDebug
```

产物位于：`app/build/outputs/apk/debug/app-debug.apk`。

## 2. Release 构建与签名

如需构建启用 R8 混淆与资源压缩的 Release APK，在仓库根目录创建本地 `keystore.properties`（已被 `.gitignore` 忽略，切勿提交）：

```properties
storeFile=/path/to/your-release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

然后执行：

```bash
./gradlew :app:assembleRelease
```

## 3. 可选本地配置（`local.properties`）

参考根目录 [local.properties.example](../local.properties.example)。以下字段全部可选，**留空即为 100% 纯离线构建**：

- `feedbackEmail`：意见反馈弹窗调起本机邮件应用时预填的收件人邮箱。
- `ratingEndpoint`：评分弹窗的可选 HTTPS 接收端点（留空时禁用提交按钮，不发任何请求）。
- `emasAppKey` / `emasAppSecret` / `emasRsaPublicKey`：可选崩溃分析凭证（留空时崩溃上报完全禁用）。

## 4. 从源码复现 `liblargenative.so`

`app/src/main/jniLibs/arm64-v8a/liblargenative.so` 用于高性能 sRGB 色彩转换与重采样，其完整 C/JNI 源码位于 `android/nima-probe/native/`。

如需自行审计并重新编译（需要 Android NDK r27+）：

```bash
cd android/nima-probe/native
./build.sh
```

详细依赖与主机核验步骤见 `android/nima-probe/native/README.md`。
