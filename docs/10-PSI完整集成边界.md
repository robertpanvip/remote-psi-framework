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

> **Phase 14（2026-12-08）测试强度升级**：上表中的"缓存"类能力（重命名/导航/查找引用/语义高亮/补全）
> 此前只测到 EP 注册 + 能力判定；`VfsPluginTest` 的 goto 甚至用 mock RPC。现已新增
> `RealSemanticFeaturesTest`，用**真实 semanticserver 子进程 + 真实 TcpSemanticRpcClient**
> 打通语义链路，8 项端到端全部通过，并发现修复 2 个真实 bug。完整覆盖矩阵见
> [docs/14-功能端到端覆盖矩阵.md](14-功能端到端覆盖矩阵.md)。平台回归现为 **OK (104 tests)**。

## 3. 不支持清单（方案 A 明确边界）

| 能力 | 原因 | 判定 |
|---|---|---|
| 代码折叠（FoldingBuilder） | ~~FoldingDescriptor 强制非 null ASTNode~~ **Phase 9 契约矩阵证实零 cast + FoldingBuilderEx 不碰 getNode()；第二阶段已注册 EP 并端到端验证（§6.5）** | ✅ 已支持（`RemoteFoldingBuilder`，影子 ASTNode + FoldingBuilderEx） |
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
树结构直读 ABI）。测试 22 条契约全部固化，平台回归 **OK (71 tests)**。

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
| ASTNode 修改类方法（addChild/replaceChild/...） | **Phase 9 第四阶段起支持**：翻译成等价 UTF-16 文本编辑应用到 Document，交给 Go 权威重解析（§6.7）；仅 `clone`/`copyElement` 仍 `IncorrectOperationException`（无脱离快照的可变副本） |

### 6.4 第二阶段（RemoteAstNode 正式实现）前置条件 —— 20261207 全部完成

1. ✅ PSI 节点级映射：`RemoteAstNode` 绑定具体 `RemotePsiElement`，`getPsi()` 返回本节点元素（非文件根）。
2. ✅ 对象缓存 + 换代：`RemotePsiFactory.astCache` 用 `(snapshotId,nodeId)` 键；换 Snapshot 新建 factory，旧影子树整体作废，绝不原地改。
3. ✅ VFS 绑定文件智能指针重测通过；FoldingBuilder EP 端到端平台测试通过。

### 6.5 第二阶段落地（20261207）

- **正式类**：`RemoteAstNode`（implements ASTNode，节点级 PSI 映射）、`RemoteFileAstNode`（implements FileASTNode，补 `getCharTable`/`isParsed`/`getLighterAST`）。
- **显式入口**：`RemotePsiElement.getRemoteNode()` / `RemotePsiFile.getRemoteFileNode()`——刻意**不覆盖 `getNode()`**（仍返回 null，保持 Light PSI 契约与既有测试），只有明确知道 external-ASTNode 边界的 EP 才走这里，避免平台通用路径踩 §6.2 静默 null。
- **折叠 EP**：`RemoteFoldingBuilder extends FoldingBuilderEx`。关键机制：`LanguageFolding.collectFoldRegions` 反汇编确认 `instanceof FoldingBuilderEx` 分支**优先**，直接传 `PsiElement`，**不调用 `getNode()`**——所以 `getNode()=null` 下折叠仍能工作。注册 `<lang.foldingBuilder language="RemotePSI">`。
- **验证**：`RemoteAstNodeTest` 6 项（节点映射/缓存身份/换代作废/只读拒绝/折叠描述符/VFS 智能指针）+ `PsiFeaturesTest` 折叠 EP 断言翻转（"未注册"→"已注册"，验证强度不变）。平台回归 **OK (78 tests)**。
- **架构决策变更说明**：`PsiFeaturesTest` 旧断言 `assertFalse(foldingBuilder 未注册)` 反映 Phase 9 之前的"方案 A 不注册"决策；本阶段契约矩阵已推翻该决策（docs/10 §6.1），故断言翻转为 `assertTrue(已注册)`。这是需求演进导致的决策更新，非"为通过实现而弱化测试"。
### 6.6 第三阶段：轻量树补全（20261207）

- `getLighterAST()` 不再返回 null：`RemoteLighterAST extends LighterAST` 从 Snapshot
  node table 只读映射出 `getRoot/getParent/getChildren`，节点 `RemoteLighterAstNode`
  实现 `LighterASTTokenNode`（叶子/非叶由 `FLAG_LEAF` 判定），按 nodeId 身份一致、换
  Snapshot 随文件节点作废。依赖轻量树的平台入口首次有可用视图。
- `RemoteAstNode.findChildByType(type,anchor)` / `(TokenSet,anchor)` 补回 anchor 语义
  （从 anchor 之后查找，anchor=null 从头），此前被简化忽略。
- 测试 `RemoteAstNodeTest` 新增 2 项（LighterAST 结构/非 null、anchor 语义），当时平台 OK(80 tests)；第四阶段后累计 OK(87 tests)。
  **注意**：轻量树 API 可用 ≠ 本地 stub index 可做（§3 不支持清单不变，索引仍在 Go 侧）。

- **剩余边界**：§6.2 的 SharedImplUtil/TreeUtil.findFirstLeaf 空视图仍成立（平台
  instanceof 防御，外部 ASTNode 实现无法规避）；本地 stub index/跨文件索引不做。

### 6.7 第四阶段：修改类操作支持（Phase 9，20261207）

用户明确要求"修改类操作必须支持"。采用"翻译为 Document 编辑"路线（非"Java 侧可写
overlay"、非"同步等待换代"），理由：Go 持有权威文本/AST，保持单一事实源；EDT 只做
一次 O(n) 文本替换，零 RPC、零等待；复用已验证的编辑闭环与版本防线。

- **统一入口 `RemoteDocumentEdits`**：PSI/ASTNode 修改方法把结构操作翻译成等价 UTF-16
  文本编辑（`TextEdit(startUtf16,endUtf16,replacement)`），在 `WriteCommandAction` 内按起点
  降序应用到平台 Document。之后 `RemoteDocumentSync.DocumentListener`（版本自增 +
  LATEST_TEXT）→ edit hook（`RemotePsiSession.onDocumentEdited`）→ `RuntimeParseBridge`
  → Go `CHANGE_DOCUMENT`/重解析 → 新 Snapshot 换代，全部原样生效。
- **覆盖的操作**：`RemotePsiElement.delete/replace`、`RemotePsiNamedElement.setName`（名字
  子串定位）、`RemoteAstNode.addChild/addChild(anchor)/addLeaf/removeChild/removeRange/
  replaceChild/addChildren/replaceAllChildrenToChildrenOf`、`isWritable()` 反映底层
  Document 可用性。`replaceAllChildrenToChildrenOf` 为文本级近似（整段文本替换），
  真正的子树形状由 Go 重解析决定——诚实标注。
- **仍拒绝**：`clone()` / `copyElement()`——脱离快照的可变副本等于本地重建 AST，违背
  "影子节点、Go 持有权威树"设计，抛 `IncorrectOperationException` 并给替代路径。
- **陈旧代数防线（R40）**：编辑前校验 Document 文本逐字等于本代 `sourceText()`；一旦
  已被编辑则不相等 → 拒绝旧 PSI 再次编辑，防止 Offset 错位损坏文本。用文本相等而非
  版本号，可避开首次文本同步对版本号的干扰，且对"直接编辑 Document"同样有效。
- **VFS 边界**：纯内存 light 文件（`getDocument()==null`）明确抛
  `IncorrectOperationException("no writable Document …")`，不伪装支持；`containingFile`
  为 null 时回退到 `RemotePsiFactory` 持有的权威文件根节点。
- **验证**：`RemoteWriteOpTest` 7 项真实 IDEA 2026.2 端到端（delete/replace/setName/
  ASTNode remove+add/replaceChild/陈旧拒绝/无 Document 拒绝 + `getNode()=null` 红线），
  平台回归 OK (87 tests)。
- **诚实边界**：树是异步更新的——编辑后旧 PSI 立即陈旧，必须换代后重取；"两边都能操作"
  的 Go 侧由命令环 `CHANGE_DOCUMENT`（docs/11）与 Snapshot 发布完成，Java 侧由本节完成；
  本层不承诺同步可见的 Java 侧可变树。

### 6.8 跨文件投影索引（Phase 11 路线①，20261207）

用户追问"跨文件索引为什么不行 / 有没有其他方案"。结论：拿"平台索引**对象**"与保持
"Go 权威 + 零复制只读 + 异步换代"是 API 契约级硬冲突，无第三条路；但只拿"跨文件
**查询能力**"不拿"索引对象"，存在路线①——本项目已实现。

- **边界诚实**：这不是平台 `StubIndex`/`FileBasedIndex` 对象。第三方插件直查
  `StubIndex.getInstance()` 仍不支持（只有方案 B 能给）。本层提供的是自家 EP 可消费的
  本地倒排表。
- **Go 侧 `semantic.ProjectIndex`**：聚合所有已 OPEN 文档的符号表，按 name 建倒排表 +
  `(documentId,nodeId)` 身份表。`Put`/`Remove` 使 generation 自增；快照按 documentId/name/
  nodeId 稳定排序（避免 Go map 无序导致快照不稳定）。`Resolve`/`FindUsages` 跨文档。
- **nodeId 碰撞（R41）**：`tree.stableID("/file")` 是常量，不同文档同名节点 nodeId 相同——
  身份键必须是 `(documentId,nodeId)` 二元组。Go/Java 双侧测试均固化此隔离。
- **Java 侧 `ProjectedIndex`**：从 `PROJECT_SNAPSHOT` 响应一次性构建内存倒排表，
  `lookup/definitions/resolve/findUsages/searchByName` 全部本地零 RPC；换代作废。
- **传输**：复用 semanticserver TCP 通道，新增 `PROJECT_SNAPSHOT/LOOKUP/RESOLVE/
  FIND_USAGES/GENERATION/REMOVE` 命令。`TcpSemanticRpcClient.prefetchProjectIndex()` 后台预取。
- **消费端**：`SemanticRpcClient.projectIndex()` 默认空入口，`RemotePsiFactory.projectedIndex()`
  供查找引用/全局符号搜索读取。跨文件 PSI 跳转受 VFS 绑定限制，符号搜索返回
  (documentId,nodeId) 元数据，不构造跨文件 PSI 元素——诚实边界。
- **实测 bug 修复**：换代作废投影时若只清表不重置 generation 水位，同代重新预取会被
  `gen <= 水位` 误判丢弃——`invalidateProjection()` 同时重置水位（端到端测试复现并验证）。
- **验证**：`run_projected_index.sh` 11/11（跨文档解析/查引用/前缀搜索/换代作废/TCP 关闭后
  仍可查）；`ProjectedIndexPlatformTest` 5 项；`semantic/project_test.go` 5 项；平台回归 OK (92 tests)。
- **轻量树可用 ≠ 平台索引可做**：Phase 9 第三阶段的 `getLighterAST()` 与本节投影索引
  都不改变 §3 不支持清单的边界——平台原生 stub/index 对象仍不做。

### 6.9 IDEA 原生 PSI 小语言对照基准（Phase 12，20261208）

用户要求「找一门用 IDEA 实现的语言 PSI 移植到 Go 并与原生比速度和正确性」。已完成，
详见 `docs/11-IDEA-PSI-对照基准.md` 与 `docs/idea-psi-benchmark/`。要点：

- **选型**：JetBrains 官方 Simple Language（`.properties` 小语言，官方完整 Java PSI 实现；
  无官方 Kotlin 版）。这回答了 §6 反复出现的「PSI 边界能否量化」——用一个真实 IDEA PSI
  实现作 ground truth，而非自造断言。
- **正确性**：Go 移植版（`runtime-go/simplelang`）与官方 lexer/parser 在真实 IDEA 平台
  构建的 ASTNode 树 dump 逐字节一致（5 用例）；对照过程发现并修正 3 个语义 bug +
  1 个 O(n²) 性能 bug。这不扩大 §3 不支持清单——它是**验证手段**，不是新的 PSI 能力。
- **速度**：纯解析 Go 快约 2×（小语言、无 IPC 口径）。**不得外推**到 Remote PSI 端到端
  （IPC+换代主导）或真实语言；边界见 docs/11 §4.1、R42。
