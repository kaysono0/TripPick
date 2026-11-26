<div align="center">
  <img src="docs/media/app-icon.png" alt="TripPick Logo" width="112" height="112" />
  <h1>TripPick · 拾途</h1>
  <p><strong>一组旅行连拍，只留最好那张 · 100% 本机离线 AI 选片</strong></p>
  <p>
    <a href="README.md"><strong>简体中文</strong></a> ·
    <a href="README_EN.md">English</a>
  </p>

  <p>
    <a href="https://github.com/kaysono0/TripPick/actions/workflows/ci.yml">
      <img src="https://github.com/kaysono0/TripPick/actions/workflows/ci.yml/badge.svg" alt="Android CI" />
    </a>
    <a href="https://github.com/kaysono0/TripPick/releases/latest">
      <img src="https://img.shields.io/github/v/release/kaysono0/TripPick?style=flat-square&color=0A665C&label=Download%20APK" alt="Download APK" />
    </a>
    <img src="https://img.shields.io/badge/Platform-Android%2011%2B%20(API%2030%2B)-0A665C?style=flat-square&logo=android&logoColor=white" alt="Android 11+" />
    <img src="https://img.shields.io/badge/Kotlin-2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/AI-100%25%20On--Device-D97706?style=flat-square" alt="On-Device AI" />
    <img src="https://img.shields.io/badge/License-Apache%202.0-1A1916?style=flat-square" alt="Apache 2.0" />
  </p>

  <p>
    <a href="#-核心亮点">核心亮点</a> ·
    <a href="#-界面一览">界面一览</a> ·
    <a href="#-端侧-ai-选片流水线">端侧 AI 原理</a> ·
    <a href="#-绝不误删的安全协议">防误删机制</a> ·
    <a href="#-快速开始">本地构建</a>
  </p>
</div>

<br />

<div align="center">
  <img src="docs/media/demo-burst-pick.gif" alt="TripPick 连拍选片演示" width="840" />
</div>

---

## ✨ 为什么做 TripPick？

每次旅行回来，相册里总躺着几百上千张连拍：同一个日落拍了 11 张、同一张合照总有人眨眼、走路顺手拍出动态模糊……
但市面上的相册清理工具往往让人犹豫：要么要求**登录账号、上传云端**，要么**按月订阅、限制免费张数**，要么**界面粗糙、一键误删让人提心吊胆**。

**TripPick（拾途）** 只专注做好一件事——**在你的手机本地，安全、克制、漂亮地帮你在连拍里挑出最好看的那张。**

| 维度 | 常见清理类 App | **TripPick · 拾途** |
| :--- | :--- | :--- |
| **隐私与网络** | 上传云端 / 强制登录 / 埋点追踪 | **100% 本机离线计算**，飞行模式完整可用，照片不出手机 |
| **费用与限制** | 订阅制 / 限制每日清理张数 | **完全免费开源**，不限照片张数，无广告、无账号 |
| **选片算法** | 简单哈希去重，看不出闭眼与糊片 | **四级端侧视觉模型**：聚类 + 美学 + 人脸/闭眼 + 清晰度排序 |
| **删除安全** | 直接触发删除，容易误删动态照 | **待删除暂存区 + 系统原生确认**，自动保护动态照片与 RAW |
| **视觉体验** | 清理工具感强，弹窗堆砌 | **现代画廊美学**，四套主题（含深色暗室），大图双图精细对比 |

---

## 📱 界面一览

<div align="center">
  <img src="docs/media/showcase-phones.png" alt="TripPick 界面展示：首页、相似照片工作区与放大对比" width="880" />
</div>

- **首页按范围整理**：支持最近 7 天、本月、按月网格与自定义日期，并展示精选回顾与近 7 天清理记录。
- **相似照片工作区**：自动聚成连拍组，**琥珀金边 +「★ 推荐」**高亮本组主角照，其余候选轻度退后；分析过程中即可边算边整理。
- **放大与双图对比**：支持手势缩放、上滑展开全组胶片网格、双图并排比对细节，一眼确认清晰度与表情。
- **四套现代主题**：轻暖现代（默认）/ 跟随系统 / 极简浅色 / 深色暗室，适配夜间看图对比。

---

## 🧠 端侧 AI 选片流水线

所有模型推理与图像预处理均在手机本地执行（LiteRT + MediaPipe + LittleCMS Native），不依赖任何云端接口：

```mermaid
flowchart LR
    A["MediaStore 索引<br/>动态照片 / RAW 保护"] --> B["1024px 共享解码<br/>LittleCMS sRGB 色彩对齐"]
    B --> C["MobileNetV3-Large<br/>1280-d 视觉向量聚类"]
    C --> D["多张相似组"]
    D --> E["NIMA 原图分条采样<br/>美学质量评估"]
    D --> F["BlazeFace Full-Range<br/>+ Face Landmarker<br/>闭眼检测 & 原图人脸锐度"]
    E --> G["组内相对多信号排序<br/>硬门控排除闭眼 / 模糊"]
    F --> G
    G --> H["★ 推荐主角照<br/>不自动删除 · 由你决定"]
```

- **共享解码与色彩一致**：通过自研 C/JNI 层（LittleCMS + Pillow 重采样内核）统一处理 P3 广色域与高分辨率原图分条采样，低内存同时保证评分一致性。
- **人像优先护栏**：BlazeFace Full-Range 检出中远景人脸，2.4× ROI 裁切送入 MediaPipe Face Landmarker 检测闭眼与原图区域清晰度，避免把闭眼或糊脸选为推荐。
- **渐进式人工整理**：分析尚未全部完成时，已产出的相似组立即开放浏览、保留与暂存，无需干等。

> 想深入了解模型选型、信号融合与内存预算，请阅读 [算法流水线说明](docs/ALGORITHM.md) 与 [技术架构文档](docs/ARCHITECTURE.md)。

---

## 🛡️ 绝不误删的安全协议

在 TripPick 里，**AI 推荐永远不等于删除授权**：

1. **三段式安全流**：`相似组挑选` → `移入应用内「待删除」暂存` → `待删除页复核 + 系统原生删除弹窗确认`。
2. **绝不悄悄动原件**：「待删除」仅是应用内标记，不移动、不加密、不自动过期，卸载 App 也不会删除系统相册里的照片。
3. **保留决策受保护**：你可以同时保留多张，已手动保留的照片不会被后续重算覆盖。
4. **特殊格式自动保护**：未验证的动态照片（Live Photo，含配对 `mp4` 封面保护）、RAW 及复合格式自动上锁保护，防止删除封面留下孤儿视频。

完整隐私承诺见 [PRIVACY.md](PRIVACY.md)。

---

## 🚀 快速开始

### 直接下载 APK 体验

不想配置编译环境？前往 [GitHub Releases](https://github.com/kaysono0/TripPick/releases/latest) 下载最新的 `arm64-v8a` 安装包（附 `SHA256SUMS.txt` 校验），安装即可完全离线使用。

### 环境要求

- Android Studio Ladybug / Meerkat 或更高版本
- **JDK 17**
- Android SDK **API 35**（`minSdk 30` / Android 11+，当前主构建目标为 `arm64-v8a`）

### 零密钥本地构建（开箱即用）

开源构建**不需要任何 API Key、签名密钥或后端配置**，直接编译即可运行 100% 离线版本：

```bash
git clone https://github.com/kaysono0/TripPick.git
cd TripPick

# 可选：查看可配置项（全部留空即为纯离线构建）
cp local.properties.example local.properties

# 运行单元测试并构建 Debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

构建产物位于 `app/build/outputs/apk/debug/app-debug.apk`。更多关于 Release 签名、`liblargenative.so` 从源码复现与模型校验的说明，请见 [本地构建指南](docs/BUILD.md)。

---

## 📂 项目结构

```text
TripPick/
├── app/                          # Android 原生应用（Kotlin + Jetpack Compose + Room）
│   └── src/main/
│       ├── java/app/sweepphoto/  # UI、媒体索引、端侧分析流水线、删除协调器
│       ├── assets/models/        # 端侧推理模型（MobileNetV3 / NIMA / BlazeFace / Face Landmarker）
│       └── jniLibs/arm64-v8a/    # LittleCMS + 高质量重采样本地库
├── android/nima-probe/native/    # liblargenative.so 完整 C/JNI 构建源码（可审计、可复现）
├── docs/                         # 架构、算法、构建文档与展示素材
├── LICENSE                       # Apache-2.0 开源协议
├── PRIVACY.md                    # 隐私与数据安全承诺
└── THIRD_PARTY_NOTICES.md        # 第三方库与模型来源许可说明
```

> 注：为保证既有试用设备可无缝覆盖安装，底层 `applicationId` 与 Kotlin 包名暂保留历史命名，对外品牌与工程名已统一为 **TripPick（拾途）**。

---

## 🗺️ 路线图

- [x] 本机离线相册索引、按日期/月份快速选范围
- [x] MobileNetV3 聚类 + NIMA 美学 + BlazeFace / 眼部闭眼与模糊门控
- [x] 相似组推荐主角高亮、放大与双图对比、待删除安全暂存
- [x] 四套现代视觉主题（轻暖现代 / 极简浅色 / 深色暗室 / 跟随系统）
- [ ] 多语言国际化（完整英文 UI）
- [ ] `foss` 纯净构建变体（构建期零网络权限，适配 F-Droid）
- [ ] 更多机型实测与 ABI 分包优化
- [ ] iOS 版本规划（Android 1.0 稳定后启动）

---

## 🤝 参与贡献与许可

欢迎提交 Issue（特别是不同 Android / HarmonyOS 机型的动态照片与删除兼容性反馈）和 Pull Request，详见 [CONTRIBUTING.md](CONTRIBUTING.md)。

- 本项目源码采用 **[Apache License 2.0](LICENSE)** 协议开源。
- 端侧模型、图标与原生图像依赖的来源与许可详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

<div align="center">
  <br />
  <sub>如果 TripPick 帮你省下了整理旅行相册的时间，欢迎点一颗 ⭐ <strong>Star</strong> 支持！</sub>
</div>
