# 15. Go 解析 + IntelliJ PsiBuilder 构建原生 AST —— 路线调研与最小 PoC

> 分支：`research/pk-builder-native-ast`
> 日期：2026-12-08
> 状态：**调研 + 最小 PoC 已完成；结论：路线可行，但需正视 PSI 层与增量解析的工作量**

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
| E | 原生 AST 意味着所有 PSI 功能（PsiTreeUtil 遍历子节点等）自动可用 | `PsiTreeUtil.findChildrenOfType` / `file.getChildren()` | ❌ **不成立**：子节点 `getPsi()==null`，`PsiTreeUtil visited=0` |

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
first AST child type=PROPERTY, getPsi()=null
file.getChildren().length=1
PsiTreeUtil visited=0
```

## 5. 结论与判断

### 5.1 这条路线成立的部分

1. **Token 接入是官方能力**：`PsiBuilderFactory.createBuilder(def, lexer, text)` 的 `Lexer` 参数
   就是外部 token 流的接入点。Go lexer 可以成为**唯一词法实现**，Java 侧无需重复实现词法。
2. **事件驱动构建可行**：Go 已完成语法分析，Java 侧 `PsiParser` 退化为纯事件消费者，
   构建出的 AST 与 IDEA 原生 parser 逐字节一致（27/30，差异是边界而非语法）。
3. **AST 所有权真正交还 IntelliJ**：`getNode()` 返回真实 ASTNode（解决当前代理方案的核心痛点），
   完整 PsiFile 流程下根节点双向链接成立。

### 5.2 必须正视的成本（不是"自动完成"）

1. **PSI 层仍需语言插件配套**：`createElement` 若返回通用 `ASTWrapperPsiElement`，
   子节点 `getPsi()` 为 null、`PsiTreeUtil` 遍历不到子节点。要让 FoldingBuilder /
   Annotator / Reference / StructureView 工作，仍需为每种节点类型提供具体 PSI 类——
   即**原生 AST 不等于 PSI 功能自动可用**。这条路线解决的是"ASTNode 所有权与 getNode()"，
   不是"PSI 生态免费获得"。
2. **Token 所有权需二选一**：Go lexer 作为唯一实现（本 PoC 采用）能避免双份词法逻辑，
   但要精确复刻 PsiBuilder 对 whitespace/comment 的 skipped-token 语义（3 例边界即此类）。
3. **增量解析**：`PsiBuilderImpl` 提供了接受 `PsiFile + 原树` 的构造重载、`getLightTree()`
   与 `ConvertFromTokensToASTBuilder`（基于 diff 的树更新），说明**增量更新有原生基础**；
   但如何把 Go 的局部重解析结果映射到 IntelliJ 的重新解析生命周期，仍需专门设计。
4. **协议与传输**：本 PoC 用文本协议验证语义；生产需紧凑二进制事件流 + 版本字段
   （DocumentVersion / ParserVersion）+ 共享内存批量传输，这部分与现有 Snapshot 基础设施可复用。

### 5.3 与现有方案对比

| 维度 | 现有（Go 维护 AST + Java 代理） | 本路线（Go 解析 + IntelliJ 原生构建） |
|---|---|---|
| AST 所有权 | Go | IntelliJ |
| `getNode()` | 代理，部分返回 null | ✅ 真实 ASTNode |
| 词法实现 | Go（唯一） | Go（唯一，本 PoC）或 Java |
| PSI 生态 | 需全面适配 | AST 原生，但 **PSI 类仍需插件配套** |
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

## 6. 环境备注

- PoC 在真实 IDEA 2026.2 平台 classpath 上运行。
- 沙箱缺少 `TeamCityReporter` / `TestClassCodeOwnerResolverImpl` 等测试框架 jar，
  JUnit teardown 会报一次 `NoClassDefFoundError`；这是环境噪音，**PoC 无真实断言失败**
  （脚本输出 `real assertion failures = 0`）。核心数据从测试方法的 `System.out` 提取，真实可靠。
