# 小说助手 NovelAssistant

安卓端 TXT 小说章节拆分工具。把超大章节按字数上限重新分段，结果写回同一个文件，文件名和位置都不变。

## 功能

- 系统文件选择器打开 TXT，无需存储权限
- 自动识别编码：UTF-8（含 BOM）→ UTF-16 → 严格 UTF-8 校验 → GBK 兜底
- **先做段落合并，再切章节**：被硬换行打断的句子会接回成完整段落（合并时不插换行符）
- 段落合并规则：空行断段、章节标题单独成段、行首缩进断段、上一句已以句末标点收尾则断段，其余视为硬换行续行
- 章节识别：`第一章` / `第123章` / `第 3 节` / `第X回` / `Chapter 1`
- 单章超过上限时按段落切分，段落本身超长才按句号切分
- 同一句话被切开时自动接回，章节标题不参与合并，不会被误改
- 每段最大字数默认 2500，界面可改
- 拆分结果直接覆盖原文件，沿用原编码写入
- 大文件只在界面显示前 2 万字符预览，实际处理完整全文

## 目录结构

```
NovelAssistant/
├── settings.gradle
├── build.gradle
├── gradle.properties
├── .github/workflows/android.yml
├── app/
│   ├── build.gradle
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/novelassistant/app/
│       │   ├── MainActivity.kt
│       │   ├── TxtSplitter.kt
│       │   └── EncodingUtils.kt
│       └── res/
│           ├── layout/activity_main.xml
│           ├── values/strings.xml
│           ├── values/colors.xml
│           ├── drawable/ic_launcher_foreground.xml
│           └── mipmap-anydpi-v26/ic_launcher.xml
└── gradle/            # 预留 wrapper 位置，当前未提交
```

## 构建

**构建不在本机执行，全部交给 GitHub Actions。**

工具链：AGP 8.5.2、Gradle 8.7、Kotlin 1.9.24、JDK 17、compileSdk 34、minSdk 26、targetSdk 34。

工作流 `.github/workflows/android.yml`：push 到 `main`、PR、或手动触发时，在 `ubuntu-latest` 上装 JDK 17 和 Gradle 8.7，跑 `gradle assembleDebug`，把 APK 作为 artifact `NovelAssistant-debug` 上传。

取 APK：仓库 **Actions** → 选对应的运行 → 页面底部 **Artifacts** → 下载 `NovelAssistant-debug`，解压即得 `app-debug.apk`。

仓库没有提交 Gradle Wrapper，CI 直接用官方 Gradle 发行包，不依赖本地环境。若要用 Android Studio 本地打开调试，IDE 会自动生成 wrapper 并同步；`local.properties` 被 git 忽略，需本机自行生成或用 `ANDROID_HOME`。

## 已知限制

- 覆盖写使用 `openOutputStream(uri, "wt")` 直接清空再写，支持该模式的 DocumentProvider 可用；极少数网盘类 provider 可能不支持写入
- 写盘过程中断（断电、进程被杀）存在损坏原文件的可能，首次使用请先备份
- GBK 识别靠严格 UTF-8 校验的排他性判断，极短文本有极小概率误判
