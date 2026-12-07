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
| 代码折叠（FoldingBuilder） | ~~FoldingDescriptor 强制非 null ASTNode~~ **Phase 9 契约矩阵证实：FoldingDescriptor 内部零 cast，只调 getText()/getPsi()，外部 ASTNode 实现可用（§6.1）** | 🟡 第二阶段候选：影子 ASTNode + FoldingBuilder EP 端到端验证后宣称 |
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

## 6. ASTNode 平台契约矩阵（Phase 9 第一阶段实测，20261207）

静态反汇编（javap checkcast/instanceof 扫描）+ 真实平台动态探测
（`AstNodeContractTest`，`ProbeAstNode`：不继承任何平台内部类的只读 ASTNode 实现，
树结构直读 ABI）。测试 22 条契约全部固化，平台回归 **OK (68 tests)**。

### 6.1 兼容（外部 ASTNode 实现可用，零 IPC）

| 入口 | 机制（反汇编证据） | 实测 |
|---|---|---|
| `FoldingDescriptor(node, range)` 构造 | 内部只调 `getText()`/`getPsi()`，零 cast | ✅ 构造 + getRange/getGroup 全通过 |
| `TreeUtil.findTopmostParent` | 纯接口遍历 `getTreeParent()` | ✅ 返回本节点 |
| `TreeUtil.findCommonParent` | 同上 | ✅ |
| UserData（putUserData/getUserData、copyable 变体） | 接口契约自实现 | ✅ roundtrip |
| `node.getPsi()/getPsi(clazz)` | 自实现绑定 | ✅ |

> **结论：代码折叠（FoldingBuilder）有救** —— 从 §3 不支持清单移出，改为
> “Phase 9 第二阶段候选”：注册真实 FoldingBuilder EP + 平台端到端折叠测试后宣称。

### 6.2 静默 null（不崩溃但返回空——比 CCE 更隐蔽）

| 入口 | 机制 | 实测 |
|---|---|---|
| `SharedImplUtil.getParent(node)` | `treeElementToPsi` 内 `instanceof TreeElement` 防御 → null | ✅ 根/非根均 null |
| `SharedImplUtil.findFileElement(node)` | `instanceof FileASTNode` 防御 → null | ✅ null |
| `TreeUtil.findFirstLeaf(node)` | `instanceof LeafElement` 判定叶子；外部实现递归终止返回 null（checkcast null 通过） | ✅ null |

> 平台"AST 视图"对外部实现呈现为**空视图**：影子 ASTNode 不得依赖这些工具。
> `checkcast` 对 null 恒通过是静默化的根源（反汇编逐字节确认）。

### 6.3 不兼容 / API 演进

| 入口 | 2026.2 实测 |
|---|---|
| `SmartPointerManager.createSmartASTNodePointer` | **API 已移除**（只剩 PsiElement 指针）。PSI 指针对未绑定 VFS/ViewProvider 的 RemotePsiFile 抛 `IllegalArgumentException: findViewProvider must not be null`——第二阶段用 VFS 绑定文件重测 |
| `FoldingDescriptor(ASTNode)` 单参构造 | 已移除（API 演进，非兼容性问题） |
| ASTNode 修改类方法（addChild/replaceChild/...） | 平台内部可变树假设；影子实现一律 `IncorrectOperationException`（编辑走 Document → Go 重解析 → 换代，R34） |

### 6.4 第二阶段（RemoteAstNode 正式实现）前置条件

1. PSI 节点级映射：probe 绑的是文件根 PSI，正式实现需 `(snapshotId, nodeId)` → RemotePsiElement 映射（与 PSI 缓存键规约一致，docs/04 §6）。
2. 对象缓存 + RemotePsiSession 换代框架内集成：换 Snapshot 整棵影子树作废，绝不原地改。
3. VFS 绑定文件的智能指针重测；FoldingBuilder EP 端到端平台测试。
