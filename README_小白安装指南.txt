========================================
HNCS 胶片相机（安卓原生版）打包安装指南
========================================

你不需要懂任何代码，也不用装任何开发软件，用 GitHub 免费云端打包就能直接拿到 .apk 安装包：

1. 解压这个压缩包到一个文件夹。
2. 登录 GitHub（https://github.com），右上角点 "+" -> "New repository"，随便起个英文名（比如 hncs-camera），选 Private（私密）或 Public，点 Create repository。
3. 在新仓库页面点 "uploading an existing file"，把解压出来的【全部文件和文件夹】一次性拖进去上传（注意：如果用苹果电脑，请先按 Command+Shift+. 显示隐藏的 .github 文件夹，确保它也一起拖进去）。
4. 页面下方点绿色的 "Commit changes" 提交。
5. 点页面顶部的 "Actions" 标签页，等待约 2~3 分钟，看到绿色对勾后点进去。
6. 往下滑到 "Artifacts"，点一下 "HncsCamera-APK" 即可下载压缩包，解压里面的 app-debug.apk 传到安卓手机安装即可！

安装后功能说明：
- 底部可实时切换 5 种风格：哈苏 HNCS、徕卡经典、佳能人像、尼康风光、索尼 FL。
- 左上角显示 "12-bit RAW 显影" 表示当前镜头正在使用真 RAW 底层显影（绕过手机暴力锐化）。
- 点右上角 "导入LUT" 可以直接从手机文件夹加载任意网上下载的 .cube 滤镜文件。
- 拍好的照片自动保存在系统相册的 Pictures/HncsCamera 文件夹中。
