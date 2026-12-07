# 10 — 完整集成 IDEA PSI：方案 A 范围与不支持清单

> **版本基线（20261207 起）**：IntelliJ IDEA 2026.2（build 262）+ JDK 25，plugin.xml `since-build="262"`。
> 切换实测详见 docs/07 R26。方案 A 的能力与边界不因版本切换而改变——`FoldingDescriptor`
> 强制 ASTNode、Light PSI `getNode()=null` 是平台长期契约，2026.2 未变。

## 1. 目标与决策

用户目标：把 Remote PSI Framework 定位为独立框架，Go 只是第一个 Runtime 实现；
在 IDEA 侧获得“完整 PSI 体验”。

**决策（方案 A）**：保持 Light PSI（`getNode() = null`），用平台 EP + Snapshot
sourceText 本地词法扫描补齐用户可感知功能；明确维护“不支持清单”。
不选方案 B（自建 ASTNode/stub/index 包装层）——它会破坏“基础 getter 零 RPC、
只读不可变 Snapshot”的核心约束，等于重写半个 IntelliJ PSI。

## 2. 已实现并真实 IDE 验证的能力

平台测试 `run_platform_test.sh`：`OK (22 tests)`（原 15 + 新增 7）。

| 能力 | 实现方式 | EP / 类 | 零 RPC |
|---|---|---|---|
| 语法高亮 | Snapshot sourceText 本地词法扫描（UTF-16 对齐） | `lang.syntaxHighlighterFactory` → `RemoteSyntaxHighlighterFactory/Lexer/SyntaxHighlighter` | ✅ |
| 结构视图 | Snapshot PSI 命名节点树 | `lang.psiStructureViewFactory` → `RemoteStructureViewFactory` | ✅ |
| 括号匹配 | 本地词法 token（{} () []） | `lang.braceMatcher` → `RemoteBraceMatcher` | ✅ |
| 查找引用 | 命名元素声明 + 平台 PsiReference 缓存 | `lang.findUsagesProvider` → `RemoteFindUsagesProvider` | ✅ |
| 悬停文档 | Snapshot 已知信息（kind/name/snapshotId） | `lang.documentationProvider` → `RemoteDocumentationProvider` | ✅ |
| 文件图标 | 已绑定文件返回 RPSI 图标 | `fileIconProvider` → `RemoteFileIconProvider` | ✅ |
| 重命名 | 语义 RPC 生成 TextEdit，WriteCommand 应用 | `renamePsiElementProcessor` → `RemoteRenameProcessor` | 缓存 |
| 诊断标注 | 异步预取 + 本地缓存 | `annotator` → `RemoteDiagnosticAnnotator` | 缓存 |
| 补全 | 异步预取 + 本地缓存 | `completion.contributor` → `RemoteCompletionContributor` | 缓存 |
| 声明导航 | resolve 缓存 | `gotoDeclarationHandler` → `RemoteGotoDeclarationHandler` | 缓存 |
| 编辑闭环 | Document 与 Snapshot 文本同步 + 版本跟踪 | `RemoteDocumentSync` + `RemoteFileViewProvider.getDocument()` | ✅ |

关键实测结论：
- 高亮 token 区间与 Snapshot 源文本逐字符一致（含中文 UTF-16 code unit）。
- Document 可取、文本与 Snapshot 一致、编辑后版本自增且最新文本可观测，供上层推给 Go 重解析。
- 所有新 EP 均由插件 ClassLoader 从 plugin.xml 加载（测试用反射断言，非同名类误判）。

## 3. 不支持清单（方案 A 明确边界）

| 能力 | 原因 | 判定 |
|---|---|---|
| 代码折叠（FoldingBuilder） | `FoldingDescriptor` 构造器强制非 null `ASTNode`；Light PSI `getNode()=null`。实测所有构造器均 checkNotNull，无法在不建 AST 的前提下生成描述符 | ❌ 不注册、不宣称 |
| PsiViewer 原生 AST 树 | 依赖 ASTNode | ❌ |
| 依赖 ASTNode 的任意 IntelliJ API（PsiTreeUtil.psiToAst、部分 inspection/intentions） | Light PSI 无 AST | ❌ |
| 本地 stub index / 跨文件索引查询 | 不做本地索引，语义在 Go 侧 | ❌ |
| 语法感知的增量重解析 | 当前 Go 全量重解析 + 稳定 ID 复用 | ❌ 后续 |
| 真实 Windows + Java21 真机 | 环境受限 | ❌ 后续 |
| >2GB Snapshot 端到端 | 仅用强制小窗口验证跨段逻辑 | ❌ 后续 |
| tsgo hover 语义文档 | 当前文档只展示 Snapshot 已知信息 | ❌ 后续 |

## 4. 编辑闭环的架构边界

`.rpsi` 物理文件初始为空，内容来自只读 Snapshot。方案 A 的受控同步：
1. `RemoteFileViewProvider.getDocument()` 首次取用时，把 `sourceText()` 写入平台 Document（WriteCommandAction）。
2. DocumentListener 记录每次编辑后的版本与文本（`RemoteDocumentSync`），**不发起 RPC、不在 EDT 等待 Go**。
3. 真正的“编辑 → Go 重新解析 → 发布新 Snapshot → 切换 PSI”由上层控制通道负责（Phase 5/6 已有跨进程原语）；本层只保证 Document 可用、文本一致、变更可观测。

这是有意的边界：PSI getter 永不阻塞；“语义刷新”是异步的、由快照版本驱动。

## 5. 未来升级到方案 B 的条件

只有当出现“必须支持 ASTNode 系 API”的硬需求（如依赖 AST 的第三方插件生态、
PsiViewer 原生树、语法感知增量重解析）时，才考虑自建 `ASTNode/FileASTNode`
包装层 + 本地 stub/index。届时需重新评估“零 RPC getter + 只读 Snapshot”约束是否仍能保持。
