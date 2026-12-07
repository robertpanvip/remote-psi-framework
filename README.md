# Remote PSI Runtime

跨语言、跨进程的 IntelliJ PSI 接入框架：Go/Rust 语言引擎通过不可变共享内存快照向 IntelliJ 提供 PSI，Kotlin 作为适配层，高频属性访问零 RPC。

## 📋 交付物：技术调研 + Phase 1-8 可验证项 + R21 + 协议 v2 多语言地基 + TypeScript 7 / tsgo + 方案 A 完整 PSI 集成

本项目当前完成**技术可行性验证 + 架构设计 + Phase 1 共享内存原型 + Phase 2 查询索引 + Phase 3 Remote PSI 适配层 + Phase 4 真实 IDE 集成门控 + Phase 5 Snapshot 版本与生命周期 + Phase 6 Document 增量同步 + Phase 7 语义 RPC + R21 VFS/EP 插件集成 + 协议 v2 多语言地基 + Phase 8 Linux 可验证项（分段 mmap / 多文件并发隔离）+ TypeScript 7 / tsgo 桥接 + 方案 A 完整 PSI 集成（语法高亮/结构视图/括号匹配/查找引用/文档/图标/重命名/Document 闭环，均基于真实 IntelliJ SDK / 真实跨进程验证）**。项目定位为独立 **Remote PSI Framework**，Go 只是第一个 Runtime 实现。所有结论基于真实源码核对与可运行原型实测，非理论推断。

### 文档（`docs/`）

| 文件 | 内容 |
|---|---|
| [01-技术可行性报告.md](docs/01-技术可行性报告.md) | 核心结论、环境偏差披露、PSI 源码分析、三个优先问题回答、修正建议 |
| [02-最终架构图.md](docs/02-最终架构图.md) | C4 架构、数据流、身份模型、线程模型 |
| [03-二进制协议定义.md](docs/03-二进制协议定义.md) | ABI v2：Header 136B（含 languageId/parserVersion）/ NodeRecord 64B、校验规则、UTF 转换、多语言地基 |
| [04-Snapshot生命周期设计.md](docs/04-Snapshot生命周期设计.md) | 状态机、租约、异常恢复、不可变性 |
| [05-Kotlin-PSI适配设计.md](docs/05-Kotlin-PSI适配设计.md) | Light PSI 路线、类结构、方法清单、兼容性边界 |
| [06-Windows共享内存原型.md](docs/06-Windows共享内存原型.md) | Windows 设计（⚠️ 环境受限未实测） |
| [07-风险清单.md](docs/07-风险清单.md) | 38 项风险，标注等级/状态/缓解 |
| [08-性能与验证数据.md](docs/08-性能与验证数据.md) | 真实跨进程测试与性能数据（含 §5.12 PSI 查询 Benchmark 与 NodeRecord 协议扩展决策） |
| [11-SharedMemoryCore.md](docs/11-SharedMemoryCore.md) | Phase 10 共享内存 arena：多代 slot + 原子发布 + reader pin + Session 接入 + SPSC 命令环（Linux，17+15 项验证） |
| [09-分阶段实施计划.md](docs/09-分阶段实施计划.md) | Phase 1-8 计划与当前进度（Phase 1-7 完成，Phase 8 部分完成） |
| [10-PSI完整集成边界.md](docs/10-PSI完整集成边界.md) | 方案 A 完整 PSI 集成范围、已实现 EP、ASTNode 契约矩阵与影子 ASTNode 折叠、不支持清单（stub/原生 AST 树等） |
| [11-IDEA-PSI-对照基准.md](docs/11-IDEA-PSI-对照基准.md) | Phase 12：把 JetBrains 官方 Simple Language（IDEA PSI 小语言）移植到 Go，与原生 IDEA PSI 逐节点对照正确性（逐字节一致）+ 纯解析速度对照（Go 快 ~2×） |

### 代码

```
runtime-go/          Go 语言引擎侧
  snapshot/          protocol.go(ABI) + builder.go(原子发布/UTF16) + 测试
  tree/              解析器 + 稳定 Node ID + 测试
  lifecycle/         Registry(版本/租约/乱序/超时/崩溃恢复) + 单测（Phase 5）
  document/          TextEdit UTF-16→UTF-8 应用器 + 单测（Phase 6）
  semantic/          符号表 + Resolve/FindUsages/Rename + 单测（Phase 7）
  tsgo/              TypeScript 7 / tsgo 桥接（LSP 仅在 Go 进程内部，IDEA 不感知）
  cmd/gowriter/      跨进程测试的 Go writer 进程
  cmd/lifecycleserver/  Phase 5 控制面独立进程(line-JSON 通道)
  cmd/documentserver/   Phase 6 文档同步独立进程(line-JSON 通道)
  cmd/semanticserver/   Phase 7 语义 RPC 独立进程(本地 TCP)
  cmd/tsgoserver/       TypeScript 7 / tsgo 桥接独立进程(本地 TCP)
  cmd/bench/         性能基准
runtime-kotlin/      Java/Kotlin 侧
  src/main/java/.../reader/  SnapshotReader.java(只读分段mmap+SnapshotValidator五层校验+nodeId索引+findElementAt二分)
                             SnapshotValidator.java(恶意输入防护:溢出/环/孤儿/深度/严格UTF-8) + PsiQueryBench.java(协议扩展决策依据)
                             Main.java + QueryTest.java + QueryBench.java
  src/main/java/.../lifecycle/  Json + ControlChannel + SnapshotLifecycle + LifecycleTest（Phase 5）
  src/main/java/.../document/   TextEdit + DocumentMirror + DocumentSyncClient + DocumentSyncTest（Phase 6）
  src/main/java/.../semantic/   TcpRpcChannel + TcpSemanticRpcClient + SemanticRpcTest（Phase 7）
  src/main/java/.../runtime/    RemoteRuntime SPI（GoRemoteRuntime/MockRemoteRuntime/RuntimeSupport/RemoteRuntimeLoader，整改 P1）
intellij-adapter/    Remote PSI 适配层（Phase 3-7 + R21 + 整改完成）
  src/main/java/.../psi/  RemotePsiElement/File/Named/Reference/Factory/Manager + VFS/EP 扩展 + SemanticRpcClient + 诊断/补全
                          + RemotePsiSession(一致性状态机) + RemoteDocumentSync(幂等监听/无invokeAndWait) + RuntimeParseBridge(异步解析桥)
  src/main/resources/META-INF/plugin.xml  fileTypeFactory + lang.fileViewProviderFactory + gotoDeclarationHandler（R21）
  src/test/java/.../psi/  PsiAdaptersTest(21断言) + TestPsiManager + RemotePsiPlatformTest + DocumentWriteTest + VfsPluginTest + Phase8ConcurrencyTest
                          + RemotePsiSessionConsistencyTest(一致性 A–I) + RuntimeSpiTest(SPI 加载/乱序/崩溃/生命周期)
                          + dev.remotepsi.reader.SnapshotValidatorTest(21 项恶意输入) —— 平台回归 OK (87 tests)
  src/main/java/.../psi/ProbeAstNode.java  影子 ASTNode 原型（契约核对用）
  src/main/java/.../psi/RemoteAstNode.java  正式影子 ASTNode（节点级 PSI 映射 + 换代作废 + 修改翻译）
  src/main/java/.../psi/RemoteDocumentEdits.java  修改类操作统一入口（PSI/ASTNode 编辑 → Document UTF-16 文本编辑 → Go 权威重解析）
  src/main/java/.../psi/RemoteFoldingBuilder.java  代码折叠 EP（FoldingBuilderEx + 影子 ASTNode）
  build_and_test.sh         Phase 3 真实 SDK 编译 + 21 断言一键脚本
  run_platform_test.sh      真实插件加载 + PlatformTestCase 一键脚本(OK 14 tests)
  run_platform_test_262.sh  真实 IDEA 2026.2 + JDK25 平台测试一键脚本（OK 94 tests）
integration/         跨进程集成测试（真实双进程）
  run_integration.sh         一键测试（Phase 1 + Phase 2）
  run_phase5.sh              Phase 5 生命周期一键测试（Go server + Java client，24 断言）
  run_phase6.sh              Phase 6 文档同步一键测试（Go documentserver + Java client，17 断言）
  run_phase7.sh              Phase 7 语义 RPC 一键测试（Go TCP server + Java client，13 断言 + 性能对照）
  run_phase8.sh              Phase 8 分段 mmap 一键测试（强制小窗口 + 默认窗口，3 组跨进程用例）
  run_tsgo.sh                TypeScript 7 / tsgo 桥接端到端验收（诊断/跳转/重命名/补全 + 时延）
  run_bench.sh               PSI 查询 Benchmark（fanout/chain × 1k/10k/100k，NodeRecord 协议扩展决策依据）
  verify_stability.py        跨进程稳定性验证（崩溃恢复/孤儿.tmp/乱序版本/1MB大文件/emoji/CRLF/10文档并发，19 项）
  verify_shm.py              SharedMemory Core 验证（逐代发布观察/高频竞态零撕裂/崩溃恢复/孤儿清理，17 项）
  verify_shm_cmd.py          SPSC 命令环验证（PING/CHANGE 换代/版本单调/SIGSTOP 超时 R33/SIGCONT 恢复/崩溃，15 项）
  verify_cross_process.py    Phase 1 双端比对器
  verify_phase2.py            Phase 2 查询比对器
  fetch_idea_sdk.py          ideaIC SDK 并发下载器（IDEA_VERSION 环境变量选版本，默认 2026.2）
```

## 🚀 运行验证

```bash
# Go 单元测试（协议/ID稳定性/UTF16）
cd runtime-go && go test ./...

# 跨进程集成测试（Go writer + Java reader 两个独立进程）
cd integration && bash run_integration.sh

# Phase 3：Remote PSI 适配层（需先下载 ideaIC SDK 并解压 lib/*.jar）
cd intellij-adapter && bash build_and_test.sh    # 21 passed, 0 failed

# Phase 4/5/7/R21/Phase8 平台层：真实 IntelliJ Platform 插件加载 + 集成测试（非 mock）
# 版本基线：IntelliJ IDEA 2026.2 (build 262) + JDK 25（plugin.xml since-build=262，仅支持 2026.2+）
cd intellij-adapter && bash run_platform_test_262.sh  # OK (94 tests, 真实 IDEA 2026.2 + JDK25：原 56 项 + ASTNode 平台契约矩阵 22 条 + Phase 9 影子 ASTNode/折叠/LighterAST 端到端 8 项 + Phase 9 第四阶段修改类操作 7 项 + Shm transport 换代/ABA/不可变性 3 项 + SPSC 命令环 updateDocument 1 项 + IDEA 原生 PSI 对照基准 2 项)
# 历史：run_platform_test.sh 为 2023.3 (233) 版本，自基线切换后仅作参考（233 无法再安装 since-build=262 的插件）

# Phase 5：Snapshot 版本与生命周期（Go lifecycleserver + Java client 两独立进程）
cd integration && bash run_phase5.sh             # 24 passed, 0 failed

# Phase 6：Document 增量同步（Go documentserver + Java client 两独立进程）
cd integration && bash run_phase6.sh             # 17 passed, 0 failed

# Phase 7：语义 RPC（Go TCP server + Java client 两独立进程）
cd integration && bash run_phase7.sh             # 13 passed, 0 failed + 性能对照

# Phase 8：分段 mmap（Go writer + Java reader 两独立进程，强制小窗口）
cd integration && bash run_phase8.sh             # 3 组跨进程用例全通过

# TypeScript 7 / tsgo 桥接端到端（Go tsgoserver + Java client + tsc --lsp --stdio）
cd integration && bash run_tsgo.sh               # 15 passed, 0 failed + 四类能力时延

# 后端可插拔：同一脚本零改动切换 tsrs（TypeScript 7 的 Rust 移植）后端
TSGO_TSC=/path/to/tsrs bash run_tsgo.sh          # 已实测 15 passed, 0 failed（docs/08 §5.11）

# PSI 查询 Benchmark（NodeRecord 协议扩展决策依据，可重复执行）
cd integration && bash run_bench.sh              # fanout/chain × 1k/10k/100k 数据表（docs/08 §5.12）

# SharedMemory Core（Phase 10 第一阶段，Linux /dev/shm 多代 arena + 原子发布）
python3 integration/verify_shm.py                # 17/17 checks passed（docs/11）
python3 integration/verify_shm_cmd.py            # 15/15 PASS（命令环 + R33 超时，docs/11 §4.2）

# 跨进程稳定性验证（崩溃恢复/乱序/大文件/emoji/并发）
python3 integration/verify_stability.py          # 19 passed, 0 failed（需先构建 documentserver 二进制）
```

预期输出：`全部跨进程集成测试通过`、Phase 3 `21 passed, 0 failed`、平台 `OK (87 tests)`、Phase 5 `24 passed`、Phase 6 `17 passed`、Phase 7 `13 passed`、Phase 8 `3 组跨进程用例全通过`、tsgo 端到端 `15 passed, 0 failed`、稳定性 `19 passed, 0 failed`。

## ⚠️ 环境偏差（如实披露）

| 方案假设 | 实际 |
|---|---|
| 现有仓库 | `/workspace` 为空，非 git 仓库 → 从零搭建 |
| 第一版 Windows | Ubuntu 24.04/Linux → Windows **未实测**，仅静态设计 |
| Java 21 | Java 20 → `FileChannel.map` API 一致，原型无实质影响 |

这三点是交付前置阻塞项，详见 [01-技术可行性报告.md](docs/01-技术可行性报告.md) §1 与 [07-风险清单.md](docs/07-风险清单.md) R12。

## ✅ 已验证的关键假设

1. Go 与 Java 作为**独立进程**通过 mmap 共享不可变 Snapshot，8 节点双端逐字段一致。
2. UTF-8/UTF-16 偏移转换（含中文）交叉验证通过。
3. Node ID 在增量编辑（插入空格/表达式）中稳定，改名才变。
4. 不可变 Snapshot 多版本共存、Go 崩溃后可读、损坏文件被拒绝。
5. 协议层 build/scan 近似线性：350 万节点 scan 仅 78ms。
6. **Phase 2**：nodeId O(1) 反查（7 万节点较线性加速 5.9 万倍）、findElementAt 二分（28 个偏移逐点验证通过）。
7. **Phase 3**：Remote PSI 适配层用真实 IntelliJ 2023.3.8 SDK（非 mock）编译通过，21 项 PSI 行为断言全绿；实测发现并修复根节点对象身份 bug。
8. **Phase 4 门控通过**：真实 `PsiManagerImpl` 环境下 `PsiTreeUtil`/`PsiElementVisitor`/`areElementsEquivalent`/`getName` 全部通过——Light PSI 满足基础 PSI 消费，无需 Kotlin 重建 AST。实测修复 `RemoteLanguage` 重复注册 bug。
9. **Phase 5 生命周期通过**：Go 控制进程 + Java 客户端两独立进程下，Lease 归零回收、乱序丢弃、会话心跳超时清理、孤儿 `.tmp` 清理且 `.bin` 保留、8 线程并发读取一致（24 项全绿）；适配层释放 Snapshot 后 PSI `isValid()` 变 false，平台回归 `OK (7 tests)`。
10. **Phase 6 文档同步通过**：Go documentserver + Java 客户端两独立进程下，TextEdit 的 UTF-16→UTF-8 映射与 Java 原生 UTF-16 应用结果逐字节一致（ASCII/中文/emoji）；version 严格递增、乱序/越界被拒；插入表达式 nodeId 复用 8/8；大文件 32001 节点解析+构建+发布 41ms、连续 20 步编辑平均 78ms/步（17 项全绿）。
11. **Phase 7 语义 RPC 通过**：本地 TCP 通道下 RESOLVE/FIND_USAGES/RENAME 正确；异步预取 + 缓存查表使 `resolve()` 零网络零阻塞；过期结果丢弃；TextEdit 经真实 `WriteCommandAction` 回写 Document（中文/emoji 偏移正确，平台 OK 10 tests）。性能对照（N=200）：逐节点 RPC P50=66µs/P99=259µs、批量均摊 ~3µs、本地缓存 P50=0µs（13 项全绿）。
12. **R21 VFS/EP 集成通过**：真实 IDE 从 `plugin.xml` 加载 fileTypeFactory、`lang.fileViewProviderFactory`、gotoDeclarationHandler；物理 `.rpsi` 文件绑定 Snapshot 后，`PsiManager.findFile` 返回远程 PSI（内容/VFS 一致、双文件隔离），声明导航 EP 返回缓存解析目标（平台 OK 14 tests）。实测确认 `LanguageFileType` 必须按 `lang.fileViewProviderFactory` 注册，且 VFS Provider 必须继承 `AbstractFileViewProvider`。
13. **协议 v2 / 多语言地基通过**：Header 追加 `languageId`/`parserVersion`/`reserved`（120B→136B，原字段偏移不变）；语言身份入 Header 而非 `typeId`，保证同一棵树 nodeId 派生与语言无关（Go 专项测试+跨进程比对均验证）；`typeId` 降级为语言内局部，Java 改为按 `(languageId, typeId)` 的 `TypeDispatch` 分派。修复真实 bug：`RemotePsiFactory` 旧 typeId 常量漂移（IDENTIFIER=4/PARAMETER=5/RETURN=7 与实际值不符，靠 named 标志兜底未暴露），已逐值对齐 Go。全量回归：Go 全绿、Phase 1-7 集成、平台 OK 14 tests（当时）。
14. **Phase 8 分段 mmap 通过**：`SnapshotReader` 改为多个只读 `MappedByteBuffer` 窗口；40B/512B 强制小窗口下 Go writer + Java reader 跨进程双端字段、UTF-16 偏移、nodeId O(1) 反查和 `findElementAt` 二分全部一致，默认单窗口路径不回归。**未真实生成 >2GB 文件**，验证的是跨段读取逻辑。
15. **Phase 8 多文件并发隔离通过**：真实 IDE 中 8 个 Snapshot 绑定 8 个物理 `.rpsi` 文件，8 线程 × 12 轮并发 `PsiManager.findFile`，平台缓存身份/文本/VFS/语言/命名元素/隔离性一致；平台回归 `OK (15 tests)`。
16. **TypeScript 7 / tsgo 桥接通过**：Go 后端进程内部拉起 `tsc --lsp --stdio`，对外仍只发布 Snapshot + 语义 RPC；Java 客户端端到端验证诊断（TS2322/TS2304/TS1003）、声明跳转、重命名（3 处 TextEdit）、补全候选（`sum.` -> toString/toFixed 等）全部准确，并统计四类能力时延。IDEA 侧仍只消费 PSI，不感知 LSP。另实测 tsrs（Rust 移植）后端：零代码改动仅换二进制，同一套 15 断言全过，证明 Runtime 可插拔。
17. **方案 A 完整 PSI 集成通过**：保持 Light PSI，用平台 EP + Snapshot 本地词法补齐可感知功能——语法高亮（`lang.syntaxHighlighterFactory`，UTF-16 token 与中文源文本逐字符一致）、结构视图（`lang.psiStructureViewFactory`）、括号匹配（`lang.braceMatcher`）、查找引用（`lang.findUsagesProvider`）、悬停文档（`lang.documentationProvider`）、文件图标（`fileIconProvider`）、重命名（`renamePsiElementProcessor`，WriteCommand 应用 TextEdit）、Document 闭环（`getDocument()` + 文本同步 + 编辑版本跟踪）。全部零 RPC/EDT 不阻塞，平台回归 `OK (22 tests)`。不支持清单见 `docs/10`。
18. **架构整改通过（一致性/安全/SPI）**：平台回归从 22 tests 扩到 **OK (56 tests)**——一致性状态机 A–I 场景（过期丢弃/身份三重校验/PSI 不可变绑定/旧代释放）、SnapshotValidator 21 项恶意输入（溢出/环/孤儿/深度/非法 UTF-8）、Runtime SPI（Mock 脚本化乱序/崩溃/生命周期）；跨进程稳定性 19/19（kill -9 崩溃恢复、孤儿 .tmp、乱序版本拒绝、1MB 文件 0.26s、emoji/CRLF、10 文档并发）；`verify_stability.py` 如实输出 [NOT-VERIFIED]（Windows Named Pipe、多项目隔离）与 [KNOWN-ISSUE]（Semantic RPC 无超时，R33）。Benchmark 数据驱动决策：**暂不扩展 NodeRecord**（docs/08 §5.12）。

## 🔜 下一步

22. **IDEA 原生 PSI 对照基准通过（Phase 12）**：按用户要求找「用 IDEA 实现的语言 PSI」移植为 Go 并与原生比速度和正确性——选 JetBrains 官方 Simple Language（.properties 小语言，官方完整 Java PSI 实现；无官方 Kotlin 版，如实标注）。Go 侧 `runtime-go/simplelang` 按官方 Simple.flex/bnf/Types 逐条移植；Java 侧用官方 lexer/parser 逐字源码在真实 IDEA 2026.2 平台构建 ASTNode 树。正确性：两侧 dump 成同格式 SExpr 逐字节 diff，5 用例（含 CJK/emoji UTF-16 偏移）全一致；对照过程发现并修正 3 个真实语义 bug（WAITING_VALUE 状态、CRLF 死分支、WHITE_SPACE 进树）+ 1 个 O(n²) 性能 bug（120× 提速）。速度（纯解析，稳态）：Go 4.1/38/385 µs vs IDEA 8.9/75/750 µs（10/100/1000 行），Go 稳定快 ~2×。平台回归 **OK (94 tests)** + `[PARITY] OK`。详见 `docs/11`。

21. **跨文件投影索引通过（Phase 11 路线①）**：不重建平台索引对象，把"跨文件查询能力"投影到 Java 内存——Go 侧 `semantic.ProjectIndex` 聚合所有已注册文档符号表、按 name 建倒排表，`(documentId,nodeId)` 复合身份（nodeId 基于结构路径，跨文档碰撞已实测隔离）；快照带 generation，换代自增。Java 侧 `ProjectedIndex` 一次性拉快照构建本地倒排表，之后 resolve/findUsages/全局符号搜索**零 RPC**。`TcpSemanticRpcClient` 后台预取 + 换代作废；`SemanticRpcClient.projectIndex()` 默认空入口，`RemotePsiFactory.projectedIndex()` 供消费端读取。实测发现并修复真实 bug：换代作废投影时未重置 generation 水位导致同代无法重新预取。端到端 `run_projected_index.sh` 11/11（跨文档解析/查引用/前缀搜索/换代作废/TCP 关闭后仍可查），平台 `ProjectedIndexPlatformTest` 5 项，平台回归 **OK (92 tests)**。

20. **修改类操作支持（Phase 9 第四阶段）**：`RemoteDocumentEdits` 把 PSI/ASTNode 的
    `delete`/`replace`/`setName`/`addChild`/`addLeaf`/`removeChild`/`removeRange`/
    `replaceChild`/`addChildren`/`replaceAllChildrenToChildrenOf` 统一翻译成 UTF-16
    Document 编辑，经既有闭环（DocumentListener → edit hook → Session → Go 重解析 → 换代）
    交给 Go 权威处理；EDT 零 RPC、零等待。`isWritable()` 反映底层 Document 可用性；
    **陈旧代数拒绝**（Document 文本与本代 sourceText 不一致即拒绝，防止 Offset 错位）；
    纯内存 light 文件明确抛 `IncorrectOperationException`，不伪装支持；
    `clone()`/`copyElement()` 仍拒绝（脱离快照的可变副本违背影子设计）。
    `RemoteWriteOpTest` 7 项真实 IDEA 2026.2 端到端全绿，平台回归 OK (87 tests)。

19. **SPSC 命令环通过（Phase 10 第二阶段②）**：arena 尾部追加无锁 SPSC 字节环（Java 写请求 / Go 读执行 / Go 写结果），payload 复用 documentserver line-JSON 契约（零新协议）；`CHANGE_DOCUMENT` 走共享内存发编辑→Go 应用 UTF-16 edits→重解析→原子发布新代→descriptor 从新 epoch 构造，`updateDocument` 不再失败；`ShmCommandChannel.call` 带 deadline 修复 R33（SIGSTOP server 后 800ms 超时、SIGCONT 恢复实测）。`verify_shm_cmd.py` 15/15（PING/换代/版本单调/未知 op/超时/崩溃/SHUTDOWN unlink）；平台测试 `testCommandChannelDrivesUpdateDocument` 真实 IDEA 2026.2 全绿，平台回归 OK (80 tests)。当前边界：单文档单消费者、语义 RPC 仍走 TCP（docs/11 §4.2、R33/R38）。

**Phase 8 剩余项**：真实 >2GB 文件端到端、Windows Named Pipe、Windows+Java21 真机回归（交付前置）、多项目隔离。Phase 8 Linux 可验证项（分段 mmap、多文件并发隔离）已完成。
**tsgo 桥接剩余项**：tsgo LSP 仅在 Go 后端进程内部；IDEA 侧诊断/补全已接 Annotator/CompletionContributor，但真实 UI 编辑操作自动化未做；tsgo 官方 Go API 尚未稳定，本桥接只依赖外部 LSP 协议。
**方案 A 剩余项**：PsiViewer 原生树、平台原生 stub index 对象、依赖 ASTNode 且走 SharedImplUtil 静默 null 的任意 API、tsgo hover 语义文档——见 `docs/10` 不支持清单。**跨文件查询能力已由 Phase 11 投影索引补齐**（Go 建倒排表 → Java 本地零 RPC 查询，非平台索引对象）。**代码折叠已由 Phase 9 第二阶段实现**（`RemoteFoldingBuilder` + 影子 ASTNode，`getNode()` 仍为 null）；**`getLighterAST()` 已由第三阶段补全**（`RemoteLighterAST` 只读映射 Snapshot）。
**诚实边界**：Go 侧当前为全量重解析 + 稳定 ID 复用，语法感知的增量重解析列为后续；纯共享内存无法计算语义（需 Go 符号表），本地缓存仅代表「预取后零网络」路径；R21 已打通 `PsiManager.findFile` 与声明导航；编辑闭环保证 Document 可用/文本一致/变更可观测，真正的 Go 重解析由上层控制通道（Phase 5/6 原语）负责；**修改类 PSI/ASTNode 操作已翻译为 Document 编辑并交给 Go 权威重解析（Phase 9 第四阶段），但树是异步更新的——编辑后旧 PSI 立即陈旧、须换代后重取**；`clone()`/`copyElement()` 与脱离快照的可变副本仍不支持；依赖 ASTNode 且走 SharedImplUtil 静默 null 的 API 仍不可用（R1/R34）；**Phase 11 投影索引提供的是跨文件"查询能力"而非平台 `StubIndex`/`FileBasedIndex` 索引对象——第三方插件直查平台索引对象仍不支持**；跨文件 PSI 跳转受 VFS 绑定限制，符号搜索返回 (documentId,nodeId) 元数据（R41）；**Phase 12 的 Go 小语言移植在正确性上与 IDEA 原生逐字节一致、纯解析快 ~2×，但这是小语言/纯解析/无 IPC 口径，不等价于真实语言或 Remote PSI 端到端 IDE 性能（docs/11 §4.1）**。
在真实 Windows + Java 21 环境完成 Phase 1 回归之前，不宣称"第一版支持 Windows"。
