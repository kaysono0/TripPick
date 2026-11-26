# TripPick 架构设计

TripPick 采用**单模块 Android 原生架构（`:app`）**，以 Kotlin + Jetpack Compose + Room 为底座，将媒体索引、端侧视觉分析、用户决策持久化与系统删除协议清晰分层，确保离线稳定性与删除安全性。

## 模块分层

```mermaid
flowchart TB
    UI["UI 层（Jetpack Compose）<br/>Home / Similar Workspace / Compare / Pending Deletion / Settings"]
    VM["状态与用例协调<br/>ViewModels · AnalysisSession · DeletionCoordinator"]
    MEDIA["媒体与格式保护层<br/>MediaStoreIndexer · FormatInspector · LivePhotoPairGuard · AnalysisDecoder"]
    AI["端侧视觉分析内核<br/>EmbeddingEngine · NimaScorer · DefectCheckPipeline · MultiSignalRanker"]
    DB["本地持久化（Room）<br/>media_items · analysis_cache · photo_decisions · deletion_batches"]
    NATIVE["Native 图像层（JNI）<br/>liblargenative.so（LittleCMS + 高质量重采样）"]

    UI --> VM
    VM --> MEDIA
    VM --> AI
    VM --> DB
    AI --> NATIVE
    MEDIA --> NATIVE
```

## 核心设计原则

1. **单一真相与决策隔离**：
   - 用户手动做出的「保留 / 待删除」决策独立存储在 `photo_decisions`，与可重建的分析缓存分离；模型升级或重新分析不会覆盖用户的保留决定。
2. **渐进式分析与人工整理并行**：
   - 分析按相册范围流式执行：相似组计算完成后即刻发布到 UI，用户无需等待全范围分析结束即可浏览、对比或移入「待删除」，已暂存照片立即从当前工作区排除且不重启后台分析。
3. **三段式删除协调器（`DeletionCoordinator`）**：
   - 暂存（Stage）仅写应用内状态，不动系统相册原件。
   - 彻底删除通过 Android `MediaStore.createDeleteRequest` 交由系统原生弹窗确认，单次上限 50 张，并逐项核验删除结果；取消、部分失败、权限变化与未核实状态分别记录，绝不把“不可访问”误报为“已删除”。
4. **格式安全护栏**：
   - 对未验证的动态照片（如配对 `lv_*.mp4` 封面）、RAW 及复合格式标记为受保护状态，禁止进入删除流程。
5. **严格离线边界**：
   - Manifest 显式移除 MediaPipe DataTransport 后台遥测组件；可选崩溃诊断与评分反馈均受构建期配置与用户同意门控，开源默认构建不产生任何网络请求。
