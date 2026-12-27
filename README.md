# 小说助手 NovelAssistant

安卓端 TXT 小说章节拆分工具。把超大章节按字数上限重新分段，结果写回同一个文件，文件名和位置都不变。

## 功能

- 系统文件选择器打开 TXT，无需存储权限
- 自动识别编码：UTF-8（含 BOM）→ UTF-16 → 严格 UTF-8 校验 → GBK 兜底
- 章节识别：`第一章` / `第123章` / `第 3 节` / `第X回` / `Chapter 1`
- 单章超过上限时按段落切分，段落本身超长才按句号切分
- 错误分段自动合并：段末不是句末标点时与下一段合并（章节标题不参与，不会被误改）
- 每段最大字数默认 2000，界面可改
- 拆分结果直接覆盖原文件，沿用原编码写入
- 大文件只在界面显示前 2 万字符预览，实际处理完整全文

## 目录结构

```
NovelAssistant/
├── settings.gradle
├── build.gradle
├── gradle.properties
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
└── gradle/wrapper/
```

## 构建

环境：JDK 11、Android SDK Platform 28、Build-Tools 28.0.3、Gradle 6.7.1、AGP 4.2.2、Kotlin 1.5.31。

仓库里没有提交 Gradle Wrapper（gradle-wrapper.jar 是二进制文件，由本机生成更可靠）。首次构建二选一：

- 用 IDE 打开项目根目录，让它自动生成 wrapper 并同步
- 或本机装好 Gradle 6.7.1 后，在该目录执行 `gradle wrapper`，之后就能用 `gradlew.bat assembleDebug`

```bat
gradle wrapper
gradlew.bat assembleDebug
```

APK 输出：`app\build\outputs\apk\debug\app-debug.apk`

`local.properties` 里的 `sdk.dir` 是本机路径，已被 git 忽略，换机器需自己生成（或用 `ANDROID_HOME` 环境变量）。

## 已知限制

- 覆盖写使用 `openOutputStream(uri, "wt")` 直接清空再写，支持该模式的 DocumentProvider 可用；极少数网盘类 provider 可能不支持写入
- 写盘过程中断（断电、进程被杀）存在损坏原文件的可能，首次使用请先备份
- GBK 识别靠严格 UTF-8 校验的排他性判断，极短文本有极小概率误判
