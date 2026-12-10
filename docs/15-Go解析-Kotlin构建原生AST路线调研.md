# 15. Go 解析 + IntelliJ PsiBuilder 构建原生 AST —— 路线调研与最小 PoC

> 分支：`research/pk-builder-native-ast`
> 日期：2026-12-08
> 状态：**调研 + 最小 PoC + 语义生态全面适配已完成（Simple 7/7、TOML 4/4）；
> 结论：路线可行，树导航与语义生态均可在原生 AST 上实现；增量解析仍需专门设计**

## 1. 为什么调研这条路线

当前 Remote PSI Framework 是「Go 维护 AST 快照 + Java/Kotlin 侧用 `RemoteAstNode`/`RemotePsiElement` 代理读取」，其已知边界：

- `ASTNode.getNode()` / `getPsi()` 在若干路径返回 null，无法直接接入依赖原生 PSI 的 IntelliJ 功能；
- FoldingBuilder / Annotator / PsiTreeUtil / Reference 需要一层额外的适配；
- Go 拥有最终 AST 树的所有权，IntelliJ 侧始终是"影子对象"。

本次调研的替代路线（来自外部方案建议）：

> **Go 作为语言解析引擎**（词法 + 语法 + 错误恢复），输出 token 流 + 语法构建事件；
> **IntelliJ 侧用真实 `PsiBuilder` 消费这些事件，构建原生 ASTNode / PSI**。
> AST 的所有权交还给 IntelliJ Platform，而不是 Go。

调研目标不是"立刻替换现有架构"，而是**用最小 PoC 验证几个决定路线成败的关键假设**。

## 2. 关键假设与验证结果

| # | 关键假设 | 验证方法 | 结果 |
|---|---|---|---|
| A | `PsiBuilder` 能接受外部 token 流（不由 Java Lexer 产生） | `PsiBuilderFactoryImpl.createBuilder(def, lexer, text)` 注入自定义 `RemoteTokenLexer` | ✅ **成立**。这是官方 API 的 `Lexer` 参数，Go token 可完全接管词法 |
| B | Go 输出的语法事件能驱动 PsiBuilder 构建出与 IDEA 原生 parser 一致的 AST | 事件驱动 `PsiParser`：`START→mark()`、`ADV→advanceLexer()`、`END→done(type)` | ✅ **成立**。批量 30 例：`tokenMismatches=0`，27 例树逐字节一致 |
| C | 构建出的 AST 是"真原生"，`getNode()` 返回真实 ASTNode | `ASTWrapperPsiElement(built).getNode() == built` | ✅ **成立**（区别于现有 `RemotePsiElement.getNode()==null`） |
| D | 走完整 `PsiFileFactory` 流程后，根节点 PSI↔AST 双向链接成立 | 自定义 Language + ParserDefinition + FileType，`createFileFromText` | ✅ **成立**：`file.getNode()==node && node.getPsi()==file` |
| E | 原生 AST + **正确注册的 `ParserDefinition`** ⇒ PSI 树导航能力（`PsiTreeUtil` 遍历、`getChildren`、`findChildrenOfType`、`getNode`/`getPsi`）自动可用 | `PsiTreeUtil.findChildrenOfType` / `file.getChildren()` | ✅ **成立**（2026-12-09 修正，见 §4.3/§4.4）：补注册 `SimpleLanguage` 的 `SimpleMinDefinition` 后 `visited=6`、每个子节点 `getPsi()!=null` 且 `getNode()!=null`。早先 `visited=0` 是 PoC 未注册 **elementType 所属 language** 的 `ParserDefinition` 导致的缺陷，不是路线限制 |

## 3. PoC 实现

### 3.1 Go 侧：`runtime-go/cmd/emitbuild`

复用已通过全语法穷举 parity 的 `simplelang.Lex()` / `Parse()`，导出"AST 构建协议"（文本，TAB 分隔）：

```
SRC\t<base64(UTF-8 source)>
TOK\t<idx>\t<elementType>\t<start>\t<end>
EVT\tSTART|ADV|END\t<elementType>\t<start>\t<end>
```

- `START/END` 对应 `PsiBuilder.mark()` / `marker.done(type)`；
- `ADV` 对应 `builder.advanceLexer()`；
- **WHITE_SPACE 与 COMMENT 不生成 ADV**：它们由 PsiBuilder 按 `getCommentTokens()` / 内建 whitespace 规则自动跳过并作为 leaf 挂入树，显式 ADV 会导致 token 指针对齐错位（实测证明）。

### 3.2 Java 侧 PoC（`intellij-adapter/src/test/java/org/intellij/sdk/language/`）

| 文件 | 作用 |
|---|---|
| `NativeBuildProtocol.java` | 解析协议；elementType 名称 ↔ 官方 `IElementType` 常量映射 |
| `RemoteTokenLexer.java` | `implements com.intellij.lexer.Lexer`，token 由 Go 流驱动 |
| `EventDrivenPsiParser.java` | `implements PsiParser`，**不做语法分析**，只把事件翻译成 `mark/advanceLexer/done` |
| `GoDrivenPsiFile.java` | 测试用 Language / ParserDefinition / FileType / PsiFile（完整 PsiFile 流程） |
| `PsiBuilderNativeAstTest.java` | 单例 PoC + 完整 PsiFile 流程验证 |
| `PsiBuilderBatchTest.java` | 批量逐字节比对（默认 30 例，可用 `PK_POC_BATCH_N` 调整） |

运行：

```bash
cd intellij-adapter
./run_pk_poc.sh 'foo = bar'          # 单例 + 批量 + 完整流程
PK_POC_BATCH_N=200 ./run_pk_poc.sh   # 扩大批量
```

## 4. 实测数据

### 4.1 单例（`foo = bar`）

```
built tree = (SIMPLE_FILE [0,9) "foo = bar"
  (PROPERTY [0,9) "foo = bar"
    (KEY [0,3) "foo") (WHITE_SPACE [3,4) " ") (SEPARATOR [4,5) "=")
    (WHITE_SPACE [5,6) " ") (VALUE [6,9) "bar")))
token mismatches = 0
tree == IDEA 原生 parser 构建结果
```

### 4.2 批量（`simple-cases.txt` 前 30 例）

```
cases=30 ok=27 fail=3 tokenMismatches=0
```

3 例差异全部是**同一边界**：源文件仅含单个被跳过 token（`" "`、`"#"`、`"!"`）。
PsiBuilder 只在"某次 advance 期间"把跳过的 token attach 到打开的 marker；这类文件在
根 marker 打开期间没有任何 ADV，故 token 未挂入树。属于"Go 事件 → PsiBuilder skipped-token
语义"的映射细节，需专门的 skipped-token 回放策略，**不影响路线结论**。

### 4.3 完整 PsiFile 流程

```
file class = GoDrivenPsiFile
tree == IDEA 原生树
root getPsi()=<file>, bidirectional OK
first AST child type=PROPERTY, getPsi()=ASTWrapperPsiElement   <-- 见 §4.4
file.getChildren().length=1
PsiTreeUtil visited=6, PROPERTY count=1                       <-- 见 §4.4
```

### 4.4 重要修正：子节点 `getPsi()`/`PsiTreeUtil` 在正确注册后**成立**

早先实测得到 `getPsi()==null`、`PsiTreeUtil visited=0`，一度写成"原生 AST 不等于 PSI 功能自动可用"。
经诊断这是 **PoC 自身的注册缺陷**：Go 事件构建的树中，子节点的 `IElementType` 是
`SimpleTypes.PROPERTY` 等，其 `getLanguage()` 返回 `SimpleLanguage`；而 PoC 只向
`LanguageParserDefinitions` 注册了 `GoDrivenLanguage` 的 `GoDrivenParserDefinition`，
`SimpleLanguage` 对应的定义是 `null`。

`ASTNodeImpl.getPsi()` 的链接建立路径是：

```
ASTNode.getPsi()
  -> SharedImplUtil: 按 node.getElementType().getLanguage() 查 ParserDefinition
  -> ParserDefinition.createElement(node)  // 通用 ASTWrapperPsiElement 即可
  -> node.setPsi(wrapper)  // AST ↔ PSI 双向链接
```

因此 `createElement` 从未被调用，子节点自然没有 PSI 包装。修正方式：
在 `runFullFlow` 中额外注册 `SimpleLanguage -> SimpleMinDefinition`（其 `createElement`
返回通用 `ASTWrapperPsiElement`）。修正后实测：

```
visit #1..#6  nodeType=PROPERTY/KEY/WS/SEPARATOR/WS/VALUE  psiGetNode=ok  nodeGetPsi=ok
PsiTreeUtil visited=6, PROPERTY count=1
first AST child type=PROPERTY, getPsi()=com.intellij.extapi.psi.ASTWrapperPsiElement
file.getChildren().length=1, direct[0].class=ASTWrapperPsiElement, isValid=true
```

**结论修正**：只要满足两个前提——(1) 树是原生 `ASTNode`；(2) 每个 `IElementType`
所属 language 都注册了 `ParserDefinition`——那么 `PsiTreeUtil` 遍历、`getChildren()`、
`findChildrenOfType()`、`getNode()`、`getPsi()` 这些**树结构级能力全部自动可用**，
且**不需要具体 PSI 子类**，通用 `ASTWrapperPsiElement` 即可。真正"不会自动"的是
**语义级能力**（见 §5.2），两者此前被混为一谈。

## 5. 结论与判断

### 5.1 这条路线成立的部分

1. **Token 接入是官方能力**：`PsiBuilderFactory.createBuilder(def, lexer, text)` 的 `Lexer` 参数
   就是外部 token 流的接入点。Go lexer 可以成为**唯一词法实现**，Java 侧无需重复实现词法。
2. **事件驱动构建可行**：Go 已完成语法分析，Java 侧 `PsiParser` 退化为纯事件消费者，
   构建出的 AST 与 IDEA 原生 parser 逐字节一致（27/30，差异是边界而非语法）。
3. **AST 所有权真正交还 IntelliJ**：`getNode()` 返回真实 ASTNode（解决当前代理方案的核心痛点），
   完整 PsiFile 流程下根节点双向链接成立。
4. **树结构级 PSI 能力免费**：正确注册 `ParserDefinition` 后，`PsiTreeUtil` / `getChildren()` /
   `findChildrenOfType()` / `getPsi()` 全部自动可用（见 §4.4，通用 wrapper 即可）。

### 5.2 必须正视的成本（不是"自动完成"）

1. **树结构级 PSI 能力自动可用（已修正）**：原生 AST + 正确注册的 `ParserDefinition`
   即可让 `PsiTreeUtil`、`getChildren()`、`findChildrenOfType()`、`getNode()`/`getPsi()`
   全部工作，通用 `ASTWrapperPsiElement` 足够，无需具体 PSI 子类（见 §4.4 实测）。
   前提是**每个 elementType 所属 language 都注册了 ParserDefinition**——PoC 早先的
   `visited=0` 就是漏注册 `SimpleLanguage` 所致。
2. **语义级能力仍需语言插件配套（不会自动）**：Rename / Goto / Reference / Annotator /
   Folding / Completion / StructureView 依赖具体 PSI 类实现的接口（`PsiNamedElement`、
   `PsiReference`）、`PsiReferenceContributor`、`Annotator`、`FoldingBuilder` 等。
   Go 只输出语法结构与 token，**不输出语义**（谁是声明、谁是引用、作用域、类型），
   因此这些功能不会自动获得。本路线解决的是"ASTNode 所有权 + 树导航免费"，
   不是"语义生态免费"。
3. **Token 所有权需二选一**：Go lexer 作为唯一实现（本 PoC 采用）能避免双份词法逻辑，
   但要精确复刻 PsiBuilder 对 whitespace/comment 的 skipped-token 语义（3 例边界即此类）。
4. **增量解析**：`PsiBuilderImpl` 提供了接受 `PsiFile + 原树` 的构造重载、`getLightTree()`
   与 `ConvertFromTokensToASTBuilder`（基于 diff 的树更新），说明**增量更新有原生基础**；
   但如何把 Go 的局部重解析结果映射到 IntelliJ 的重新解析生命周期，仍需专门设计。
5. **协议与传输**：本 PoC 用文本协议验证语义；生产需紧凑二进制事件流 + 版本字段
   （DocumentVersion / ParserVersion）+ 共享内存批量传输，这部分与现有 Snapshot 基础设施可复用。

### 5.3 与现有方案对比

| 维度 | 现有（Go 维护 AST + Java 代理） | 本路线（Go 解析 + IntelliJ 原生构建） |
|---|---|---|
| AST 所有权 | Go | IntelliJ |
| `getNode()` | 代理，部分返回 null | ✅ 真实 ASTNode |
| 词法实现 | Go（唯一） | Go（唯一，本 PoC）或 Java |
| 树导航（getNode/getPsi/PsiTreeUtil） | 代理，部分失效 | ✅ 原生自动可用（通用 wrapper 即可，需按 elementType language 注册 ParserDefinition） |
| 语义生态（Rename/Goto/Ref/Folding/Annotator） | 需全面适配 | AST 原生，但 **语义实现仍需插件配套** |
| 跨进程 | 查询零 IPC（共享内存读快照） | 构建完成后查询零 IPC（全在 IDE 进程内） |
| 构建成本 | 发布 Snapshot | 每次文档变化需重新构建原生 AST |
| 增量更新 | Snapshot 换代 | 需映射 Go 局部重解析 ↔ PsiBuilder diff |

### 5.4 建议

- **不建议立即整体替换**现有架构。本路线最契合的场景是：目标语言已有 IntelliJ 插件
  （有完整 PSI 类 / Reference / Folding / Annotator），只是希望把**词法+语法分析引擎换成 Go**。
- **建议的下一步**（若决定推进）：
  1. 用本 PoC 的 `RemoteTokenLexer` 接入一个**已有完整 PSI 类**的语言插件的 ParserDefinition，
     验证 `ASTNode.getPsi()`、`PsiTreeUtil`、`FoldingBuilder`、`Annotator`、Reference 端到端；
  2. 解决 skipped-token 回放（消除 3 例边界差异）；
  3. 设计"Go 增量事件 → PsiBuilder 原树 diff"的增量更新通道；
  4. 与现有共享内存 Snapshot 方案做构建延迟 / 查询延迟的对照 benchmark。
- 若目标只是"让 `getNode()` 可用 + Folding/Annotator 能跑"，**在现有方案上补齐 ASTNode
  代理**可能成本更低；本路线的价值在于**长期把 AST 所有权交还平台**，减少持续适配负担。

## 6. 语义生态全面适配（2026-12-09，Simple + TOML）

在已验证的「Go 事件 → PsiBuilder 原生 AST」之上，补齐语义生态并端到端测试。
用户选定路线：**Java 侧标准 PSI 实现**（Go 只输出语法 + token，语义由 Java 侧
标准 IntelliJ 扩展点基于原生 AST 计算），**Simple + TOML 两个语言都做**。

### 6.1 一个决定实现形态的关键事实

> **IntelliJ 叶子 token 节点固定用 `LeafPsiElement` 包装，`ParserDefinition.createElement`
> 只对复合节点生效。** 因此 KEY/VALUE/SEPARATOR 这类叶子无法通过 `createElement`
> 换成自定义 PSI 类；叶子的语义必须走 `PsiReferenceContributor`。复合节点
> （PROPERTY / TABLE / KEY_VALUE）则可由 `createElement` 分派到具体 PSI 类。

这一点纠正了最初「所有节点都能用 createElement 分派具体类」的假设，直接决定了
Simple 用 `PsiReferenceContributor`、TOML 直接复用官方具体 PSI 类的实现形态。

### 6.2 Simple 语言（自建具体 PSI 类 + 自建语义扩展点）

| 功能 | 实现 | 验证结果 |
|---|---|---|
| 具体 PSI 类 | PROPERTY → `SimplePropertyElement implements PsiNamedElement`（`createElement` 分派） | 3/3 PROPERTY 分派成功，`getNode().getPsi()==self` |
| PsiTreeUtil 遍历 | 原生 AST + 统一语言 | `findChildrenOfType` 命中具体类 |
| PsiReference | VALUE 叶子 → `PsiReferenceContributor` 贡献 `SimpleValueReference` | `bar→PROPERTY bar`、`foo→PROPERTY foo`、`qux→null` |
| GotoDeclaration | `GotoDeclarationHandler` 走 `resolve()` | VALUE bar → PROPERTY bar ✅ |
| FindUsages | `FindUsagesProvider` + `PsiTreeUtil` 扫描 | descriptiveName/type/引用计数正确 ✅ |
| Annotator | 未解析 VALUE 报 error | 仅 `qux` 报错 ✅ |
| Folding | `FoldingBuilderEx` 每 PROPERTY 一个 descriptor | 3 regions，占位符 `foo = ...` ✅ |
| Rename | `RenamePsiElementProcessor`：`setName` 改 KEY + 引用 `handleElementRename` 同步 | `foo→alpha`，1 处 VALUE 同步且重解析到新声明 ✅ |

运行：`./run_semantic_poc.sh` → `OK (7 tests)`，`real assertion failures = 0`。

### 6.3 TOML 语言（复用官方具体 PSI 类 + 官方语义扩展点）

TOML 是 bundled 插件，`IElementType` 通过反射从 `org.toml.lang.psi.TomlElementTypes`
取得（名称与 Go 全语法穷举 parity 一一对应）。Go 侧新增 `cmd/emitbuild_toml` 复用
已通过 parity 的 `toml.Lex`/`toml.Parse`；Java 侧注册的 `GoTomlDefinition` 仅把
`createLexer`/`createParser` 换成 Go 事件驱动，**`createElement`/`createFile`/节点类型
全部委托官方 `TomlParserDefinition`**，从而构建出的树直接使用官方具体 PSI 类
（`TomlKeyValueImpl` 等）。

| 验证项 | 结果 |
|---|---|
| Go 事件构建原生 TOML AST | `PsiTreeUtil traversed=27, realNode=27`，`KEY_VALUE=2, TABLE=1` |
| 官方具体 PSI 类分派 | `PsiNamedElement` 实例 = 3（官方 `TomlKeyValue` 等） |
| 官方 BraceMatcher | EP 注册 `org.toml.ide.TomlBraceMatcher`，`brace pairs=3` |
| 官方 FoldingBuilder | `org.toml.ide.folding.TomlFoldingBuilder`，`folding regions=1` |
| 结构视图节点 | `KEY_VALUE=2, TABLE=1` |

运行：`./run_toml_semantic_poc.sh` → `OK (4 tests)`，`real assertion failures = 0`。

### 6.4 结论

语义生态在这条路线上**可以全面适配**，且有两种成熟模式：

1. **语言已有完整插件**（TOML）：把 lexer/parser 换成 Go 事件驱动，`createElement`
   委托官方定义 → **官方 PSI 类 + 官方语义生态直接复用**，适配成本最低。
2. **语言无现成插件**（Simple）：复合节点用具体 PSI 类（`PsiNamedElement`）、叶子用
   `PsiReferenceContributor`，按标准扩展点补齐语义 —— 全部基于原生 AST + PsiTreeUtil，
   **零 RPC、零远程代理**。

这印证了调研的目标场景：Go 作为唯一语言解析引擎，IntelliJ 平台拥有 AST 所有权并
原生承载语义生态。真正未解决的是**增量解析**（Go 局部重解析 ↔ PsiBuilder 原树 diff）
与 skipped-token 边界（§4.2 的 3 例），不影响语义生态已打通的结论。

## 7. 环境备注

- PoC 在真实 IDEA 2026.2 平台 classpath 上运行。
- 沙箱缺少 `TeamCityReporter` / `TestClassCodeOwnerResolverImpl` 等测试框架 jar，
  JUnit teardown 会报一次 `NoClassDefFoundError`；这是环境噪音，**PoC 无真实断言失败**
  （脚本输出 `real assertion failures = 0`）。核心数据从测试方法的 `System.out` 提取，真实可靠。

## 8. 阶段 3：真实增量编辑换代（2026-12-10）

评审四阶段的阶段 3。核心缺口：**版本一致性状态机原先只在影子 PSI 路径存在**
（`RemotePsiSession → RemotePsiFactory`），原生 AST 路径（Go 解析 → PsiBuilder →
原生 PsiFile → ByidTreeService）在文件打开后就"定格"，编辑无法驱动
「新 Snapshot → 新原生 AST → 原子换代」。本阶段补齐这条链路。

### 8.1 实现：NativePsiSession（原生换代会话）

`intellij-adapter/src/main/kotlin/dev/remotepsi/psi/NativePsiSession.kt`，与影子
`RemotePsiSession` 同语义，但产出原生 PsiFile。严格保持评审锁定的身份模型：

| 身份 | 归属 | 换代行为 |
|---|---|---|
| Snapshot NodeID / Reader | Go | 每次编辑发布新 Snapshot，稳定 nodeId 由结构路径复用 |
| PsiFile / ASTNode 对象 | JVM | 换代建新树；旧 PsiFile 继续绑定旧 Snapshot 至生命周期结束 |

状态机：`CURRENT ─edit(dv++)→ PARSING ─onSnapshotReady(dv)→ SWITCHING(psiGeneration++)→ CURRENT`。
- **版本闸门**：只接受 `resultDv == 当前 dv` 的在途结果；乱序/迟到结果一律丢弃，
  且在 rebind 之前二次校验（杜绝把 byId 入口绑到过期树）。
- **不可变绑定**：每代 `(PsiFile, Reader, snapshotId)` 三元组保活；`NativeTreeIndexer`
  按 `(documentId, snapshotId)` 隔离，旧代查询只解析旧代元素，不串代。
- **原子换代**：`buildFromSnapshot` 在 EDT 写锁内建新树并由 `ByidTreeService.bind`
  替换当前入口；旧树不被重指向、不混用。
- **只读模式**：无 executor 时编辑进 DIRTY，不发跨进程请求。

### 8.2 异步桥与装配

- `NativeRuntimeParseBridge`：`RemoteRuntime.requestSnapshot` 后台执行，结果 marshal
  回 EDT 写锁内调用 `onSnapshotReady`（PsiBuilder 建树必须在 EDT）；失败计数 +
  errorSink，会话保持 DIRTY 重试。
- `NativePsiSessions`：documentId → 会话注册表；`configureRuntime` 注入后端（Go→Rust
  换 binary 零改动）；Factory 打开原生树时 `register + adoptInitial + installEditHook`，
  避免二次建树。未装配后端时只读。
- `RemoteFileViewProviderFactory`：建树后登记换代会话（幂等，重复打开不换代）。

### 8.3 实测（IDEA 2026.2，`run_stage3_verify.sh`，10/10 通过）

| 评审项 | 实测结果 |
|---|---|
| 初始绑定 | 当前代 = v1，dv=1，byId 指向新树 ✅ |
| 编辑换代 | dv 单调递增，旧 PSI 读旧 Snapshot 不污染 ✅ |
| 快速连续编辑 | dv=4，三次解析请求携带 dv=2/3/4 ✅ |
| 乱序结果 | v3 先到接受、v2 迟到丢弃且不覆盖 ✅ |
| 撤销/重做 | dv 单调递增不回退，文本回退触发新一轮换代 ✅ |
| 格式化 | 仅空白变化，Go 增量 nodeId 全部复用（实测 8/8 节点 id 相同）✅ |
| 异步桥端到端 | MockRuntime 后台结果经 EDT 换代，dv 一致 ✅ |
| 语义版本校验 | GenerationListener 换代回调 + isSemanticStale ✅ |

### 8.4 诚实边界

- Go 侧仍是**全量重解析 + 稳定 nodeId 复用**（`documentserver` 的 CHANGE_DOCUMENT），
  非语法感知的局部 AST diff；IntelliJ 原树复用（PsiBuilder diff / light tree）是后续优化，
  本阶段不为增量复用破坏两边身份模型。
- `NativeTreeIndexer.attach` / `RealPsiByIdExecutor` 仍要求 Snapshot/PSI 节点数严格相等，
  不符显式失败（ABI 契约不可静默降级）。
- EDT 写锁内建树：大文件换代仍在 EDT 完成（IntelliJ PSI 线程契约所限），增量建树耗时
  优化属于性能阶段，本阶段聚焦正确性与版本一致。
- `NativePsiSessions.unregister` / `ByidTreeService.unbind` 已备好文档关闭清理钩子，
  但生产文档关闭事件的接线不在本阶段范围。

回归：`run_bugfix_verify.sh` 18/18、`run_stage3_verify.sh` 10/10、
`run_compact_bench.sh` 阶段 1 基准零回归、Go document/tree/snapshot/gx 全绿。

## 9. 阶段 4：GX 真实语言接入（2026-12-10）

评审四阶段的最后一阶段。目标：让 GX（languageId=6）真正走通阶段 1-3 的
原生 PSI 路径，并对照 GX Parser 结果与 PSI 树、验证定义/引用/重命名/补全、
多文件/跨包/泛型/JSX，与 VS Code LSP 对拍。

### 9.1 缺口定位

GX 语义后端其实早已就绪（`runtime-go/gx/service.go` + `gxserver`，docs/24）：
gxcore.Parse/Analyze/Query/Workspace 已覆盖定义/引用/重命名/补全/跨包/类型/实现，
并有 20+ Go 测试。**真正的缺口**：intellij-adapter 的产线装配只有 `TsgoSemanticService`，
`.gx` 快照打开后 rpc 恒为 NOOP——GX 的统一语义从未接到原生 PSI 路径。

### 9.2 实现：GX 语义后端装配

- `GxSemanticService.kt`（applicationService）：系统属性 `-Drpsi.gx.server/-out`
  配置时懒启**单个共享 gxserver 进程**（跨文件/跨包 gxcore.Workspace 必须看到所有
  已打开文档），每 documentId 一个 client 共享 channel，后台预取 tokens/hover，零
  EDT 阻塞。未配置时 disabled，零副作用。
- `TcpSemanticRpcClient.openGx`：复用 OPEN_DOCUMENT 协议，额外带 importPath
  （区分同名包 a/util 与 b/util）。
- `RemoteFileViewProviderFactory`：按 Snapshot 的 `languageId` 分发后端——
  GX(6)→GxSemanticService，其余→TsgoSemanticService。`plugin.xml` 注册新服务。
- `runtime-go/cmd/gxwriter`：用 gxcore.Parse 发布 languageId=6 快照 + AST 期望 JSON。

### 9.3 关键 bug 修复：gxcore 声明锚点乱序导致 PsiBuilder 丢节点

**本阶段发现并修复一个真实的生产 bug**（用户原则：发现问题视为 bug，立即解决）。
带方法/类型声明的 GX 源码，gxcore AST 的子节点 add 顺序非源码序：
- 方法：先 add 名字锚点(offset 104)、后 add receiver(offset 94)；
- 类型：先 add 名字(offset 59)、后 add TYPE_SPEC(offset 54)。

Snapshot 节点表顺序 = PSI 前序 = token 发射序，必须单调不回退。直接按 gxcore
`ast.Nodes` 顺序发 token 会回退(104→94)，PsiBuilder 丢一个节点 → Snapshot 32 节点
vs PSI 31 节点，byId 绑定抛异常（评审 P1-2 ABI 契约）。这正是阶段 4
「对照 GX Parser 结果与 PSI 树」要捕获的问题。

**修复**（`gx/snapshot.go sourcePreorder`）：Snapshot 节点表改用「源码序前序」——
按子树**最小叶子偏移**排序兄弟节点（不是节点自身 Start：TYPE_SPEC 自身 Start=54
但子树首叶在 74，必须排在名字锚点 59 之后）。nodeId 由 gxcore FNV 固化、语义边
按 nodeId，重排只改物理顺序，不改身份/语义——LSP 侧行为完全不变。字节守卫同步
更新（`TestSnapshotByteGuard`）。回归 `TestStage4SnapshotSourcePreorder` 固化
「叶子 token 序单调」、`TestStage4DeclNodesPreserved` 固化「声明节点一个不丢」。

### 9.4 对照与对拍实测

| 评审项 | 实测 | 证据 |
|---|---|---|
| GX AST ↔ 原生 PSI 树 | 32 节点全部一一对应：nodeId 身份、TYPE_<typeId> 类型、父子结构、前序同构 | `GxAstPsiParityTest` 7 checks ✅ |
| 定义/引用/重命名/补全 | byId + 位置两条路径均通 | `gx/service_test.go` 8 项 ✅ |
| 多文件/跨包/同名包/点导入 | 精确边落目标包，不串包 | `gx/gx_test.go` 20 项 ✅ |
| 泛型/JSX | 结构层非空、Snapshot 发布成功 | `TestStage4GenericAndJsxTree` ✅ |
| 与 VS Code LSP 对拍 | PSI 出口(gx.Service)与 LSP 出口(gxcore.Query/Workspace 同一门面)逐字段一致 | `TestStage4LspParity` ✅ |
| 跨包端到端 | 定义/rename 精确落目标包 | `TestStage4CrossPackageEndToEnd` ✅ |

> 说明：PSI 与 VS Code LSP 共用 gxcore 统一核心（Query/Workspace），
> "对拍"验证两个出口没有偷换按名近似实现——一旦任一出口漂移，测试立即失败。

### 9.5 建树耗时基准（评审建议：完整建树，非纯解析）

`run_fullbuild_bench.sh`：同一份 properties 源码，两种路径完整建树：
- A 原生 IDEA Parser：SimpleLexerAdapter + SimpleParser + getTreeBuilt；
- B Go Parser + PsiBuilder：simplelang.Parse → Snapshot → toCompact →
  buildFromSnapshot（含真实 VirtualFile/provider + byId 绑定校验）。

| 规模 | IDEA 原生 | Go+PsiBuilder | 比值 |
|---|---|---|---|
| 100 行(340 节点) | 181 us | 409 us | 2.26x |
| 1000 行(3400 节点) | 1026 us | 2449 us | 2.39x |

比值含 B 路径额外的 provider 装配 + byId 节点数校验（A 路径无这些），是
**完整建树**的公平对比。`run_compact_bench.sh` 阶段 1 基准零回归。

### 9.6 诚实边界

- GX 语义由 gxserver 单进程承载：所有 `.gx` 文档共享一个进程是跨包语义的
  前提；进程崩溃会由 `failedDocs` 隔离，不影响其他语言后端。
- 生产 IDE 默认未配置 `-Drpsi.gx.server/-out`，GX 快照走 NOOP（结构可用、语义壳）；
  需显式配置才启用真实 GX 语义——与 tsgo 后端的装配方式一致。
- 文档关闭到 `GxSemanticService.close/unregister` 的接线不在本阶段范围（钩子已备）。
- GX 真实 `.gx` 文件类型注册见 §10（本阶段聚焦"语义接通 + 结构对拍"，文件类型外观单独收尾）。

回归：`run_bugfix_verify.sh` 18/18、`run_stage3_verify.sh` 10/10、
`run_stage4_verify.sh`（1 平台对拍 + gx/gxserver 43 Go 全绿）、`run_compact_bench.sh` 零回归、
`go test ./...` 全绿。

## 10. GX 文件类型注册（阶段 4 诚实边界收尾，2026-12-10）

§9.6 留的尾巴："GX 真实 `.gx` 文件类型注册到 IDEA"。本节点补齐。

### 10.1 核心设计：一个语言，多个 FileType

关键决策：**GX FileType 归属同一个 `RemoteLanguage("RemotePSI")` 单例，不新建语言**。
IntelliJ 一等公民设计允许一个 Language 注册多个 FileType。收益：

| 维度 | 决策 | 理由 |
|---|---|---|
| 语言身份 | `GxFileType : LanguageFileType(RemotePSI)` | plugin.xml 10 个扩展点（annotator/completion/navigation/highlighter/structureView/folding/braceMatcher/findUsages/documentation）全绑 `language="RemotePSI"`，归属同一语言即全部自动复用，零重复注册 |
| 语义分发 | 仍按 Snapshot `languageId==6` | 阶段 4 已接通 `GxSemanticService`（gxserver + gox-core）；文件类型只管"识别 .gx + 图标 + 扩展名"，不引入第二套语义路径 |
| 建树/换代 | 与 `.rpsi` 完全同一条原生路径 | `GxFileType.INSTANCE` 与 `RemoteFileType.INSTANCE` 都经 `RemoteFileViewProviderFactory → NativeAstBuilder.buildFromSnapshot → PsiBuilder` |

文件：`intellij-adapter/.../psi/GxFileType.kt`（新增）、`RemoteFileTypeFactory.kt`（consume 两种扩展名）、
`RemoteFileIconProvider.kt`（.gx → GX 图标）、`NativeAstBuilder.kt`（`RemoteAstPsiFile.getFileType()`
改为委托 `viewProvider.fileType`，让 PsiFile 按真实 VirtualFile 报告 GX/RPSI，不再硬编码 RPSI）、
`RemoteFileViewProviderFactory.java`（`DOC_NAME` 正则接受 `doc-<id>.gx`）。

### 10.2 `.gx` → Snapshot 绑定

复用 §4 起的命名约定：`doc-<documentId>.gx` → snapshot 目录 `latestFor(documentId)` →
`SnapshotReader`（header `languageId=6`）→ 语义分发到 GX 后端。与 `.rpsi` 对称，零 RPC 阻塞。

**诚实边界**：Snapshot header 无 URI 字段，`doc-<id>.gx` 依赖外部（gxserver/gox-lsp）先
OPEN_DOCUMENT 发布快照并告知 documentId。因此"任意文件名的真实 .gx 直接打开即出树"仍需
外部按约定命名代理文件；在 EDT 同步发 `SNAPSHOT_PATH(uri)` 不可取（TcpRpcChannel 无读超时），
本节点不引入该路径。

### 10.3 实测（`run_gxfiletype_verify.sh`，3 平台测试 / 16 checks 全绿）

| 项 | 结果 |
|---|---|
| FileTypeFactory 消费 `.gx→GX`、`.rpsi→RPSI` | ✅ |
| GX/RPSI 归属同一 RemotePSI 语言单例 | ✅ |
| `.gx` 快照(languageId=6) → Factory → 原生 PSI 树，PsiFile 报告 GX fileType | ✅ |
| 原生树 nodeId/byId 与 Snapshot 对齐（32 节点 attached=32，根 id 可解析）| ✅ |
| GX 图标 EP 对已绑定 `.gx` 返回非空图标 | ✅ |
| 回归：`.rpsi` PsiFile 仍报告 RPSI | ✅ |

回归：`run_bugfix_verify.sh` 18/18、`run_stage3_verify.sh` 10/10、`run_stage4_verify.sh` 全绿、
`run_compact_bench.sh` 零回归、`go test ./...` 全绿。
