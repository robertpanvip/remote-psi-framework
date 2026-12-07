## [11:45] - [功能实现]: 完成 R21 VFS/FileViewProvider/声明导航真实 IDE 插件集成

- **文件**: `intellij-adapter/src/main/resources/META-INF/plugin.xml`、`RemotePsiBridge.java`、`RemoteFileViewProviderFactory.java`、`RemoteFileViewProvider.java`、`RemoteLightFileViewProvider.java`、`RemoteGotoDeclarationHandler.java`、`RemotePsiFile.java`、`RemotePsiFactory.java`、`run_platform_test.sh`、`VfsPluginTest.java`
- **决策**: `.rpsi` 使用 `lang.fileViewProviderFactory`（LanguageFileType 场景）；VFS Provider 继承 `AbstractFileViewProvider`；内存 PSI 保留轻量 Provider；插件扩展类由插件 ClassLoader 加载，测试只用平台接口+反射绑定。
- **验证**: 真实 ideaIC 2023.3.8 插件加载，`run_platform_test.sh` → `OK (14 tests)`；Go 全量测试、Phase 3 21 断言、Phase 5/6/7 集成全部 PASS。

## [11:45] - [Bug修复]: 修复 R21 实测发现的 6 个集成问题

- **文件**: 同上
- **决策**: 按平台真实调用契约修正，不以编译通过代替 IDE 实测。
- **验证**: 问题包括 EP 类型选错、Provider 未继承平台基类、类加载器不一致、LightVirtualFile 绕过 EP、根节点 findElementAt 丢失 containingFile、EP 属性名错误；全部由真实 IDE 测试复现并修复。

## [11:45] - [文档沉淀]: 更新 R21 已完成状态与诚实边界

- **文件**: `README.md`、`docs/09-分阶段实施计划.md`、`docs/08-性能与验证数据.md`
- **决策**: R21 标记完成；Phase 8 剩余项限定为 >2GB 分片、Windows Named Pipe、Windows+Java21 真机；明确 PsiViewer UI 未验证。
- **验证**: 文档与测试脚本结果交叉核对。

## [12:25] - [架构演进]: 协议 v2 多语言地基 + typeId 漂移 bug 修复

- **背景**: 用户问"支持很多语言架构是否合适/要不要拆仓"。审计发现核心骨架语言无关，但 typeId 全局扁平且两侧常量漂移是硬伤；建议先单仓插件化、按触发条件再拆仓，用户同意做第 1 步。
- **决策纠偏**: 语言身份放 Header（languageId/parserVersion），不塞进 typeId——否则改变 stableID 路径输入、破坏 nodeId 稳定性。typeId 降为语言内局部，Java 按 (languageId,typeId) 的 TypeDispatch 分派。
- **改动**: protocol.go(Header 120→136B, Ver 1→2)；builder.go(BuilderInput 加 lang/parser，默认 toy=1)；Gowriter/Main 输出新字段；verify_cross_process.py 比对新字段；RemotePsiFactory 常量逐值对齐 Go + TypeDispatch；RemotePsiElement.getReference 走策略；protocol_v2_test.go 新增 2 测试。
- **修复的真实 bug**: ① RemotePsiFactory typeId 常量漂移(IDENTIFIER=4/PARAM=5/RETURN=7 与实际不符，靠 named 兜底未暴露)；② run_integration.sh 编译缓存——源码更新后陈旧 class 用旧 PROTOCOL_VERSION 误读，改为按时间戳重编。
- **兼容性**: HeaderSize 变化使 v1 文件失效，run_platform_test.sh/run_integration.sh 改为运行时重新发布 v2 快照；reserved≠0 fail-fast。
- **验证**: 清空所有缓存后全量回归——Go 全绿、Phase1+2 PASS、Phase3 21 passed、平台 OK 14 tests、Phase5/6/7 PASS。
- **文档**: docs/03(ABI v2)、docs/09(协议v2章节+进度)、README(13项)、docs/07(R17更新+新增R22)。
- **拆仓路径**: A 单仓插件化(当前)→B protocol 抽 SDK(3~5语言)→C 每语言独立仓(多团队)。

## [12:41] - [Phase 8]: 完成 Linux 可验证项（分段 mmap + 多文件并发隔离）
- **文件**: `SnapshotReader.java`、`Main.java`、`run_phase8.sh`、`Phase8ConcurrencyTest.java`、`run_platform_test.sh`，以及 README/docs/03/07/08/09 更新。
- **决策**: 不变更 ABI v2；Java 侧把单 `MappedByteBuffer` 改为多个只读窗口（默认 1GiB，`-Drpsi.mmap.segmentSize` 可覆盖），用 40B/512B 小窗口验证跨段读取。平台层新增 8 Snapshot/8 物理 VFS 文件的 8 线程并发隔离测试。
- **验证**: Go 全绿；Phase 1/2/5/6/7 PASS；Phase 8 三组跨进程用例全通过；Phase 3 21 passed；平台 OK (15 tests)。
- **诚实边界**: 未真实生成 >2GB 文件；Windows Named Pipe、Windows+Java21 真机、多项目隔离、PsiViewer UI 仍未做。

## [13:10] - [架构接入]: TypeScript 7 / tsgo 桥接（Go 内部 LSP + PSI 不感知）
- **背景**: 用户要求接入 TypeScript-Go / tsgo，并验证错误诊断、跳转、重命名、补全与耗时。
- **纠偏**: 用户提醒"要做 PSI，不要变成 LSP"。明确边界：LSP 仅存在于 Go 后端进程内部，IDEA 侧只消费 Snapshot + PSI + SemanticRpcClient。
- **事实**: tsgo 官方 Go API 标记 "API not ready"，稳定入口是 `tsc --lsp --stdio`；microsoft/typescript-go 已并入 microsoft/TypeScript。
- **改动**: Go 侧新增 `tsgo` 包（LSP client/token 级 TS 树/桥接服务）与 `cmd/tsgoserver`；Java 侧 `TcpSemanticRpcClient` 增加 `openTsgo`、诊断/补全预取与缓存；适配层新增 `RemoteDiagnosticAnnotator`、`RemoteCompletionContributor`，`plugin.xml` 注册 annotator 与 completion.contributor。
- **修复的真实 bug**: ① tsc/tsgo 会用字符串 LSP id（如 `ts1`），Go LSP client 原只支持数字 id，导致 `lsp client closed`；② LSP 行/列转 UTF-16 offset 未计入换行符，导致重命名/跳转偏移偏 1，实测 add 调用点应为 73 而非 72/75。
- **进程内直调实测（用户追问）**: 尝试以 Go 库方式 import tsgo——需 Go ≥ 1.26（本机 1.21，经 goproxy.cn 下载 go1.26.11 工具链后实测）；编译器硬性拒绝 `use of internal package github.com/microsoft/typescript-go/internal/ast not allowed`。tsgo 全部编译器能力（ast/parser/checker/binder/evaluator/api）在 `internal/` 下，无公开库 API，cmd/tsgo 是 main 包。结论：LSP 子进程是 tsgo 当前唯一稳定入口，非架构偏好；已记入 R23。
- **tsrs 可插拔实测（用户要求接入）**: tsrs = Oxc/Cloudflare 的 TypeScript 7 Rust 移植（npm tsrs@7.1.0-rc.1）。`--lsp --stdio` 与 tsgo 同构，零代码改动仅换 `TSGO_TSC` 指向 tsrs 二进制，同一套 15 断言全过（诊断 TS2322/2304/1003、跳转、重命名 3 edits、补全 6 候选）；时延单次采样：rename 14ms vs tsgo 41ms、诊断预取 5.75ms vs 23.69ms。结论：换后端=换二进制，Runtime 可插拔主张成立；tsrs 时延不作为性能结论（实验性项目 + 单次采样）。
- **验证**: `integration/run_tsgo.sh` 端到端 15 passed, 0 failed：3 条诊断、声明跳转、3 处重命名、`sum.` 补全候选全部准确，并输出四类能力时延；真实 IDE 平台回归 `OK (15 tests)`。
- **诚实边界**: tsgo Go API 不稳定，只依赖外部 LSP；IDEA UI 编辑自动化未做；Go 侧仅 token 级 PSI 树。

## [15:15] - [方案A] - 完整集成 IDEA PSI（用户选方案 A：Light PSI + 平台 EP + Snapshot 扫描）
- **决策**: 用户问"怎么完整集成 IDEA PSI"，审计后给出方案 A（用户可感知功能完整）vs B（API 100% 兼容/自建 ASTNode+stub），用户明确选方案 A。
- **先审计**: plugin.xml 现有 5 个 EP；toy 快照节点表只存结构节点+标识符/数字叶子（括号/分号不在表里）→ 高亮/括号基于 sourceText 本地词法扫描，结构视图基于 PSI 节点树。
- **实现**: 新增 8 个类（RemoteTokenTypes/RemoteLexer/RemoteSyntaxHighlighter/RemoteSyntaxHighlighterFactory/RemoteStructureViewFactory/RemoteBraceMatcher/RemoteFindUsagesProvider/RemoteFileIconProvider/RemoteDocumentationProvider/RemoteRenameProcessor/RemoteDocumentSync），plugin.xml 注册全部 EP；getDocument() 不再返回 null，接通真实 Document + 文本同步 + 编辑版本跟踪。
- **实测 bug/边界**: ① `FoldingDescriptor` 所有构造器均 checkNotNull(ASTNode)，Light PSI 无 AST → 折叠不可实现，明确不注册 EP 并列入不支持清单（docs/10，R24）；② 测试初版误用 ViewSplitter 包/getSyntaxHighlighter 重载/KeyedLazyInstance，均按 SDK 实测签名修正；③ 折叠断言由"存在"改为"明确不存在"。
- **测试**: 新增 PsiFeaturesTest（7 项：EP 注册、高亮 token、UTF-16 中文偏移、括号、结构视图、语义 provider、Document 闭环）；平台 `OK (22 tests)`；全量回归 Go/Phase1-8/tsgo/适配层全绿。
- **文档**: 新增 docs/10（方案 A 范围 + 不支持清单），更新 README/docs/07(R19/R24/R25)/docs/09/日记。

## [17:05] - [版本基线] - 切换到 IntelliJ IDEA 2026.2（build 262）+ JDK 25，平台测试 22/22 通过
- **背景**: 用户明确"只支持 26 年 3 月以后的新版 IDEA"，插问 2026.2 是否可用后拍板 **2026.2 为基线**（since-build=262，用 2026.2 SDK 编译保证最低版本兼容）。
- **版本实测**: 官方 products API 元数据滞后仍列 2025.3；直链实测 `idea-2026.2.tar.gz`（1.49GB，2026-07-16）与 CloudFront `ideaIC-2026.2.zip`（640MB）均 206 存在；build=262.8665.258。
- **七项真实发现（全部实测）**: ① `product-info.json` `minRequiredJavaVersion=25`——2026.2 用 Java 25 字节码（major 69），JDK 21 不够，下载 Temurin 25.0.5.1；② SDK 不再内置 testFramework/junit，正确坐标 `com.jetbrains.intellij.platform:test-framework:262.8665.258`（从 Gradle 插件 jar 反编译 TestFrameworkType$Platform 获得，仓库 `cache-redirector.jetbrains.com/www.jetbrains.com/intellij-repository/releases`；此前按旧坐标 com.jetbrains.intellij.idea:testFramework 探测全 404）；③ `PlatformTestCase` 类被删除，5 个测试类迁移 `BasePlatformTestCase` + JUnit4 静态断言导入；④ `PsiManager` 新增 3 抽象方法（findFile/findViewProvider 的 CodeInsightContext 重载 + addPsiTreeChangeListenerBackgroundable），TestPsiManager 桩补齐——佐证 2026.1 线程模型重构落地；⑤ JDK25 需 `--add-opens java.base/sun.nio.fs`（PathClassLoader 初始化）与 `sun.nio.ch`（shutdown 阶段 DirectBuffer）；⑥ 关键排障链：`idea.plugins.path` 自定义目录导致 bundled 插件不扫描 → IDEA CORE 内容模块（bookmarks/lucene.common/structureView/testRunner）未解析 → 本插件被"依赖 IDEA CORE which cannot be loaded"连带排除（12 失败）；改为 `-Didea.plugins.path=$SDK/plugins` 并把插件装入 bundled 目录后 22/22 全绿；⑦ classpath 混入 `plugins/*/lib/*.jar` 会触发 "Package is not specified" 崩溃，只能加 `lib/*.jar` + 测试框架 jar。
- **改动**: 新增 `intellij-adapter/run_platform_test_262.sh`（2026.2 专用 runner，argfile 传超长 classpath）；plugin.xml 加 `<idea-version since-build="262"/>`；`fetch_idea_sdk.py` 参数化（IDEA_VERSION 环境变量，HEAD 探测总大小）；5 个测试类 extends BasePlatformTestCase；TestPsiManager 补 3 方法。
- **验证**: 平台测试（真实 IDEA 2026.2 + JDK25）`OK (22 tests)`；全量回归全绿：Go 测试、Phase 1+2/5/6/7/8、tsgo 15 passed。
- **线程模型影响面（2026.1 破坏性变更）**: 本插件无自定义 KeyListener/MouseAdapter/AnAction/VFS listener，正面命中为零；仅测试代码 `runReadAction` deprecated（仍可用）。docs/07 记 R26。
- **诚实边界**: 2023.3 (233) 平台因 since-build=262 不再可装插件，旧 runner 保留仅作历史参考；Windows/Java25 真机、>2GB 端到端、PsiViewer UI 仍未做。
