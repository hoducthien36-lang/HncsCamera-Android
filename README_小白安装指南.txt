==================================================
HNCS 胶片相机 v2.0.0（开源专业色彩科学引擎版）
==================================================

核心色彩架构（融合 darktable + RawTherapee / Adobe DNG 1.7 开源标准）：
1. 12-bit RAW 底层显影 + 自动读取安卓 Post-RAW 曝光增益，解决手机 RAW 普遍偏暗问题。
2. DNG 双光源色温插值 + Bradford 色适应，还原准色 ProPhoto RGB 宽色域底片。
3. 5 套内置 36×12×8 ProPhoto-HSV 三维色度表（哈苏 HNCS / 徕卡经典 / 佳能人像 / 尼康风光 / 索尼 FL）。
4. 完整移植 darktable Sigmoid 广义对数逻辑曲线 + CIE xy 原色旋转衰减矩阵，高光丝滑滚降。
5. 点右上角「导入色彩」原生支持三大专业格式：
   - .dcp （Adobe Lightroom / RawTherapee / DCamProf / GitHub 开源 HNCS.dcp 相机配置文件）
   - .cube（达芬奇 / Lightroom 3D LUT）
   - .png （RawTherapee 开源胶片模拟 HaldCLUT，如富士、柯达胶片包）

云端打包方法：
把压缩包全部解压，拖进原来的 GitHub 仓库覆盖上传 -> 点 Commit changes -> 等 Actions 变绿后下载 app-debug.apk 安装。
