# AI 自动答题助手 (Android Kotlin 工程)

支持单选、多选、判断、填空、简答五类题型，集成离线 ML Kit 中文 OCR、自定义 OpenAI 兼容 API 及多模态识图能力。

## 方式一：GitHub Actions 零配置云端打包 APK（推荐，无需安装 Android Studio）
1. 在 GitHub 新建一个私有或公开仓库。
2. 将本压缩包解压后的所有文件（务必包含 `.github/workflows/build-apk.yml`）上传/推送到仓库的 `main` 分支。
3. 打开仓库顶部的 **Actions** 页面，等待约 2~3 分钟编译完成。
4. 点击构建记录底部的 **Artifacts -> AutoQuizAssistant-debug-apk**，下载解压即可得到 `app-debug.apk` 安装到手机。

## 方式二：Android Studio 本地编译
1. 使用 Android Studio（Ladybug 或更新版本，内置 JDK 17）直接打开解压后的根目录。
2. 等待 Gradle Sync 完成。
3. 点击顶部菜单 **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**，在 `app/build/outputs/apk/debug/` 下获取 `app-debug.apk`。
