# 小说助手 NovelAssistant

安卓端 TXT 小说章节拆分工具。把超大章节按字数上限重新分段，结果写回同一个文件，文件名和位置都不变。

## 功能

- 系统文件选择器打开 TXT，无需存储权限
- 自动识别编码：UTF-8（含 BOM）→ UTF-16 → 严格 UTF-8 校验 → GBK 兜底
- **处理顺序**：解析章节 → 合并相同章节 → 逐章段落合并 → 超长拆分 → 标题压缩
- 合并相同章节：上一轮拆出的「（2）」「（3）」续段，去掉尾部数字后与前一章同名（或只剩章号）则并回一章，同一文件反复处理结果不变
- 章节标题行压缩到 19 字以内：超长的标题末尾接「…」；续段标题写成「章号（序号）名字」，序号紧跟章号，例如 `第三十四章（2）李楚的心魔所在`，这样目录只显示十来个字时序号也不会被截掉，换卷之后同章号还能靠名字区分。超过 19 字的标题行会被阅读器当成正文吞掉，整章从目录里消失
- 段落合并规则：空行断段、章节标题单独成段、行首缩进断段、上一句已以句末标点收尾则断段，其余视为硬换行续行（合并时不插换行符）
- 章节识别：`第一章` / `第123章` / `第 3 节` / `第X回` / `Chapter 1`；`第X卷` / `第X部` 只有整行独立（可带很短的名字）才算章节，正文里「第三卷呢，我还是会……」这类句子不会被误切
- 单章超过上限时按段落切分，段落本身超长才按句号切分
- 同一句话被切开时自动接回，章节标题不参与合并，不会被误改
- 末段不足 300 字时，与上一段按段落重新均分，避免出现只有几十字的空壳章节，两边都不超过上限
- 正文里以「第X回 / 第X章」开头的段落（对白居多，如`“第一回合，东！”`）会被接回上一段，不让阅读器凭空切出一个假章节
- 界面底部显示当前安装包版本号，方便确认装的是哪一次构建
- 每段最大字数默认 1500，界面可改
- 拆分结果直接覆盖原文件，沿用原编码写入
- 大文件只在界面显示前 2 万字符预览，实际处理完整全文

## 目录结构

```
NovelAssistant/
├── settings.gradle
├── build.gradle
├── gradle.properties
├── .github/
│   ├── workflows/android.yml          # 构建 + 签名 + APK 产物 + Android Lint
│   ├── workflows/codeql.yml           # CodeQL 代码扫描（security-and-quality）
│   ├── workflows/dependency-review.yml# PR 依赖漏洞审查
│   └── dependabot.yml                 # 依赖与 actions 版本自动升级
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
```

（不使用 Gradle Wrapper，CI 直接调用官方发行包。）

## 构建

**构建不在本机执行，全部交给 GitHub Actions。**

工具链：AGP 8.13.2、Gradle 8.14.3、Kotlin 1.9.25、JDK 17、compileSdk 34、minSdk 26、targetSdk 34。

工作流 `.github/workflows/android.yml`：push 到 `main`、PR、或手动触发时，在 `ubuntu-latest` 上装 JDK 17 和 Gradle 8.14.3，然后构建并上传 APK 作为 artifact `NovelAssistant-apk`。用的 action 版本：`checkout@v7`、`setup-java@v6`、`upload-artifact@v7`、`codeql-action@v4`、`dependency-review-action@v5`。

## 签名

release 包用固定密钥签名，密钥库**不入库**，通过 GitHub Actions Secret 注入。

- Secret 名：`NOVELASSISTANTKEYSTOREBASE64`，值为 release 密钥库（PKCS12）的 base64
- 工作流把它还原成临时 `.jks`，通过环境变量 `KEYSTORE_FILE` 交给 Gradle，并顺带把 `VERSION_CODE` 设为 `github.run_number`、`VERSION_NAME` 设为 `1.0.<run_number>`
- 未配置该 Secret 时自动退回 `assembleDebug`，主干照常出包
- Groovy DSL 注意：签名参数用 `signStoreFile` / `signKeyAlias` 这类前缀变量，不能与 `keyAlias`、`storePassword` 等 DSL 方法同名，否则会被解析成 `String.call()`
- 本地密钥库位置：`E:\doubao\.keys\novelassistant-release.jks`（alias `novelassistant`）
- 证书 SHA-256：`A7:E6:4E:7E:97:3A:22:C7:24:4D:4E:64:00:C4:1E:8F:F6:B3:E8:5C:FE:2D:A5:CE:85:B3:47:01:11:94:D2:ED`
- CI 的 “Verify APK signature” 步骤会在日志里打印实际签名证书指纹，可用来核对是否同一把钥匙

**密钥库丢了就无法给已装应用做覆盖升级**（签名不一致会安装失败，需先卸载）。请把 `E:\doubao\.keys\novelassistant-release.jks` 连同密码 `novelassistant2026` 备份到本机仓库之外。

取 APK：仓库 **Actions** → 选对应运行 → 页面底部 **Artifacts** → 下载 `NovelAssistant-apk`，解压得 `app-release.apk`。

仓库没有提交 Gradle Wrapper，CI 直接用官方 Gradle 发行包，不依赖本地环境。若要用 Android Studio 本地打开调试，IDE 会自动生成 wrapper 并同步；`local.properties` 被 git 忽略，需本机自行生成或用 `ANDROID_HOME`。

## 代码分析与安全扫描

四个通道，全部在云端跑，本机不装扫描器。

| 通道 | 文件 | 触发 | 作用 |
|---|---|---|---|
| CodeQL 代码扫描 | `.github/workflows/codeql.yml` | push / PR / 每周一 / 手动 | `java-kotlin` + `security-and-quality` 规则集，结果进仓库 Security → Code scanning |
| Android Lint | `android.yml` 内两步 | 每次构建 | 权限误用、API 调用、明文传输、无用资源等；结论以注解形式输出 |
| 依赖漏洞审查 | `.github/workflows/dependency-review.yml` | 仅 PR，且有可比对依赖变更时 | 引入 high 及以上漏洞依赖时失败并评论；依赖图为空或不可用时整段跳过，不刷红线 |
| Dependabot | `.github/dependabot.yml` | 每周一 08:00 | 自动给 gradle 依赖和 workflow 里的 actions 版本提升级 PR；AGP / Kotlin 只放行 minor、patch |

关于配额与可见性：

- 仓库**公开**时，CodeQL 与 dependency-review 免费无限次
- 仓库改为**私有**后，code scanning 与 dependency-review 属于 GitHub Advanced Security 付费能力，会停用；Dependabot 安全更新与依赖警报对私有仓库仍免费
- CodeQL 用 `build-mode: manual`（工作流里在 init 之后先 `gradle assembleDebug` 再 analyze）；纯 Kotlin 工程用 `none` 抽不到代码，会直接 Analyze 失败
- 依赖审查跑前会先查 `dependency-graph/compare` 接口：返回非 200（依赖图关闭/不适用）或结果为空时整段跳过。因此本仓库零外部依赖时不会出现红叉
- Dependabot 对 `com.android.application`、`com.android.library`、`com.android.tools.build:gradle`、`org.jetbrains.kotlin.android`、`org.jetbrains.kotlin:kotlin-gradle-plugin` 忽略 `semver-major`。要升 AGP 9 / Kotlin 2 时必须手工连带升级 Gradle 与编译 DSL，不能靠自动 PR

## 已知限制

- 覆盖写使用 `openOutputStream(uri, "wt")` 直接清空再写，支持该模式的 DocumentProvider 可用；极少数网盘类 provider 可能不支持写入
- 写盘过程中断（断电、进程被杀）存在损坏原文件的可能，首次使用请先备份
- GBK 识别靠严格 UTF-8 校验的排他性判断，极短文本有极小概率误判
