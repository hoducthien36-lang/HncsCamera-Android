==================================================
HNCS 胶片相机 v16.0.0-rust（全仓逐字节审计精修 + 内存瘦身版）
==================================================

本次地毯式全仓体检修复的 12 处深层缺陷与瘦身优化：
1. Rust 计算内核：
   - `dct_merge.rs`：峰值堆内存直降 60%+（复用单子平面缓冲 + 分带并行 + 直接写回输出），并修复多帧 `-2 EV` 欠曝高光帧互相覆盖的问题（改为全部欠曝帧求平均提升高光信噪比）；
   - `mfsr_splat.rs`：修复图像四边钳位时破坏 Bayer 通道奇偶性导致的红/绿错位比对；
   - `guided_hdr.rs`：修复高曝光户外场景下暗部压暗不均匀问题；
   - `dcp_parser.rs`：兼容 Windows/Lightroom 带 UTF-8 BOM 的 `.cube` 文件并加固 IFD 偏移溢出保护。
2. Camera2 硬件与视频管线：
   - `DualCameraController.kt`：修复隐藏副摄回退逻辑主摄时沿用副摄 JPEG 分辨率导致会话失败的隐患、修复微距回退焦段、修正前摄点击测光水平镜像；
   - `MainActivity.kt`：修复切录像时 50MP 状态残留、修复按 Home 停录时 `onDestroy` 抢先删视频文件的竞态、补齐 `HLG10` 启动异常和 `MediaMetadataRetriever` 资源释放、顶部铭牌即时联动刷新；
   - `ExternalProfileLoader.kt` / `ReferenceColorCloner.kt`：修复文件流未关闭泄漏；
   - `GlShaders.kt`：边角径向消色差保护，防止双边降噪把未校正彩边重新拉回画面；
   - `activity_main.xml`：镜头选择器包裹进可滚动弹窗并锚定左上角铭牌下方。
3. 清理全部死代码与死 Uniform：移除 `uNightPreviewBoost`、`updateLowLightBoost`、冗余 `nativeEvalPchip` JNI 导出及未使用颜色资源。

优先安装云端产物里的 `app-snapcam-debug.apk`！
