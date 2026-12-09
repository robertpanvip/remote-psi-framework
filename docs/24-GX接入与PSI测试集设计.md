# 24. GX 接入 framework 与 PSI 测试集设计（2026-12-09）

## 0. 诉求与决策链

用户诉求（原话链）：

> 把 robertpanvip/idea-plugin.git 接入我们这个呢，这个库之前实现我感觉实现的很有问题。
> 我觉得你可以参考 idea 实现的 go 语言 psi 集成的测试集，来设计我们 gx 这门语言的测试集。
>
> （补充）gox-lsp 实现不标准，我想找参照物。

经澄清，拍板的方向：

1. **仓库**：确认是组织仓库 `gox-projects/idea-plugin`（`robertpanvip/idea-plugin` 是 404）。
   GX 语言本体在 `robertpanvip/gox-core`（`.gx` 后缀，编译到 Go 的薄语法层，273 个 `_test.go`）。
2. **核心归属（最终决策）**：**核心语言实现全部写在 gox-core**——一份统一 AST + 语义分析，
   **既服务 LSP 也服务 PSI**，导出稳定 API。用户原话："核心写在 gox-core 那边，既服务于 lsp 也服务于 psi，然后导出方法给 idea-plugin 用，idea-plugin 又依赖于我们这个项目"。
3. **framework 是桥梁**：idea-plugin 是 JVM，不直接调 Go；它依赖本 framework，framework 内部的
   Go 进程 import gox-core 核心，生成 Snapshot + 语义，经共享内存 / byId / RPC 喂给 idea-plugin。
   不需要额外 RPC server 或静态链接方案——framework 本身就是跨语言桥梁。
4. **测试集**：以 **JetBrains 官方 Go 插件的 PSI 集成测试集**为范本，落在 **IDEA 平台测试层**，给 idea-plugin 补真 PSI 树测试。
5. **gox-lsp**：不标准，找参照物（标准 LSP 实现 + 标准库），一并整改；整改后 LSP 也改为消费 gox-core 统一核心。

本文是**设计文档**，先对齐方案再实现。事实均可复核（GitHub API / 本仓库 docs/17-23）。

---

## 1. 现状诊断（三仓）

### 1.1 gox-projects/idea-plugin —— "实现很有问题"的实证

38 个文件、179 KB、标准 Gradle IDEA 插件（`org.jetbrains.intellij.platform 2.10.5`，Kotlin 2.3，JVM 21）。
核心链路：

| 组件 | 实现 | 问题 |
|---|---|---|
| `GoxParserDefinition` | `parse()` 只有 `while(!eof) advanceLexer()`，把整条 token 流铺成根下**叶子序列** | **没有语法树**——无函数/类型/语句/表达式节点，`getParent()` 永远是文件 |
| `GoxReferenceContributor` / `GoxSymbolReferenceProvider` | `GoxDeclarations.findDeclarationOffset()` 每次 resolve **重新词法扫描全文** | O(n) 每次跳转；按"前一个 token 是 var/const/sig/let""后跟 `:=`"等**词法启发式**判声明，正是我们项目已否定的"按名字解析" |
| 引用挂载 | 两套管线并存（旧 `PsiReferenceContributor` + 新 `psi.symbolReferenceProvider`），都调同一个扫描 | 逻辑重复；源码里残留 `LOG.info("ref query…")`/`resolve HIT/MISS`/`parse called` 调试日志 |
| 语义导航 | 全靠官方内置 LSP（`com.intellij.modules.lsp`）跑 `gox-lsp` | PSI 只是"给悬停下划线挂个叶子"，真正的定义/引用/补全都在进程外 LSP |

现有测试 4 类（纯 JUnit + 1 个平台测试）：`GoxRegistrationTest`（XML contains）、`GoxDeclarationsSpecTest`（5 例声明扫描）、`GoxHighlightingSpecTest`（token→主题 key）、`GoxLexerSpecTest`（词法分类）。
**没有一个是 PSI 树结构测试**——这正是要补的缺口。

### 1.2 gox-core —— 语言核心与两套 LSP

- 编译器：`pkg/compiler`（273 个测试文件，`defect-test-matrix.md` 记录 A–E 组缺陷回归）。
- 轻量 LSP 门面：`pkg/goxlsp`（浏览器/WASM 用，符号表-based）。
- 桌面 LSP：`internal/lsp`（手写 JSON-RPC + switch 分发 + 符号表语义）。
- 补全门面：`pkg/gxcomplete`（`internal/typecheck` 的 public facade，点号成员补全走真实类型图）。

### 1.3 本仓库 remote-psi-framework —— 双轨 PSI

- **轨 A（Light PSI）**：`RemotePsiElement extends LightElement`，`getNode()` 返回 null，直读不可变 Snapshot，零 RPC；身份 = `(snapshotId, nodeId)`。
- **轨 B（原生 AST）**：`NativeAstBuilder` 用协议驱动的 `ParserDefinition` + `EventDrivenPsiParser`，经 `PsiFileFactory.createFileFromText` 建**真正的原生 PSI 树**，再由 `RealPsiByIdExecutor` 前序绑定稳定 id，`ByidTreeService.bind(documentId, psiFile)` 接入 byId 服务。
- **轨 B 是接入 GX 的关键**：它有真实 `ASTNode` / `ParserDefinition`，能支撑 `ParsingTestCase`。

### 1.4 三仓关系图（最终架构：gox-core 单一核心 + framework 桥梁）

```
              ┌─────────────────────────────────────────┐
              │  gox-core (Go) —— 唯一语言核心           │
              │  · compiler: Token/Analysis/Bindings    │  ← 已有
              │  · typecheck: Definition/TypeInfo        │  ← 已有
              │  · 新增统一 AST(带稳定 nodeId) + API     │  ← 本方案要建
              └───────┬─────────────────────┬───────────┘
                      │ 导出 API            │ 导出 API
          ┌───────────┘                     └────────────┐
          ▼                                              ▼
   ┌─────────────┐                          ┌──────────────────────────┐
   │ gox-lsp     │                          │ remote-psi-framework     │
   │ (Go 进程)   │                          │ (桥梁: Go runtime +       │
   │ stdio LSP   │                          │  Kotlin PSI 适配)         │
   │ 调统一核心  │                          │ import gox-core →        │
   └─────────────┘                          │  结构→Snapshot/byId      │
                                            │  语义→RPC 预取缓存        │
                                            └────────────┬─────────────┘
                                                         │ 依赖 framework
                                                         ▼
                                            ┌──────────────────────────┐
                                            │ idea-plugin (Kotlin/JVM)  │
                                            │ .gx 文件类型/高亮/PSI/IDE │
                                            └──────────────────────────┘
```

**为什么 framework 是桥梁、不需要额外跨语言方案**：idea-plugin 是 JVM，不能直接调 Go；
但它**不需要**直接调——只依赖 framework。framework 内的 Go 进程 import gox-core，
把统一核心结果编码成 Snapshot + 语义响应，经共享内存 / byId / RPC 喂给 Kotlin 侧。
gox-lsp 与 framework 是 gox-core 的两个**平等消费者**，共用同一份 AST + 语义——根治
当前"两套 LSP 实现 + 符号表近似"的漂移。

---

## 2. 接入方案：gox-core 核心 → framework 桥梁 → idea-plugin

### 2.1 gox-core 要导出的"统一核心 API"

现状盘点（已核实）：gox-core **有语义、无层级 AST**——
`pkg/compiler` 导出扁平 `Token{Kind,Text,Pos}` + `Analysis.Symbols()/TypeAt()/Bindings`；
`pkg/goxlsp.Session` 导出 `DefinitionAt/HoverAt/CompleteAt/ReferencesAt/DocumentSymbols`；
`internal/typecheck` 有 `Definition/TypeInfo`。缺的是**带 parent/child/稳定 id 的层级 AST**。

设计：在 gox-core 新增一个公共包（如 `pkg/gxcore`），导出统一 API：

| API | 职责 | 复用的现有底座 |
|---|---|---|
| `Parse(src) *AST` | Token 流 → 层级 AST（FUNCTION_DECL/TYPE_DECL/ENUM/BLOCK/EXPR…），前序分配稳定 nodeId | `compiler.Token` + 新写的结构 parser |
| `(*AST) NodeByID(id)` / `Parent(id)` / `Children(id)` | 结构导航 | 新 AST |
| `Analyze(ast) *Semantics` | 物化精确引用边（refToDef/defToRefs）+ 符号表 + 类型 | `compiler.Analysis`/`Bindings`/`typecheck` |
| `Semantics.Resolve(id)` / `References(id)` / `Hover(id)` | 语义查询（by nodeId，非按名） | `goxlsp.Session` 语义方法改造为 by id |
| `BuildSnapshot(ast, sema, ids...) []byte` | 输出 framework Snapshot（结构层），languageId=6 | 仿 simplelang `snapshot.go` |

- **gox-lsp 改造**：`internal/lsp` 与 `pkg/goxlsp` 的语义处理改调 `gxcore.Analyze` + `Semantics.*`，
  不再各维护符号表——统一核心，消除漂移（详见 §4）。
- **framework 改造**：`runtime-go` 新增 `gx` adapter，import `github.com/robertpanvip/gox-core/pkg/gxcore`，
  调 `Parse`+`Analyze`+`BuildSnapshot`，产出 Snapshot 与语义响应；通过现有 byId/IPC 通道给 idea-plugin。

### 2.2 idea-plugin 依赖 framework

- idea-plugin 负责：`.gx` 文件类型、语法高亮、IDE 集成；`build.gradle.kts` 增加对 framework 产物的依赖。
- `.gx` 文件走 framework 的 `RemoteFileViewProviderFactory` + `autoBind` 注入真实 rpc；
  移除 `GoxParserDefinition` 的假 PSI 与两套按名扫描；PSI 树由 framework 轨 B（`NativeAstBuilder`）承载。
- 这是重写级改动，节奏见 §2.3。

### 2.3 落地批次（每批可独立验证/回滚）

| 批次 | 内容 | 验证 |
|---|---|---|
| P0 | gox-core 新增 `pkg/gxcore`：统一 AST parser（Token→层级树，稳定 nodeId）+ `Parse/NodeByID/Parent/Children` | Go 单测：AST 结构逐节点断言 + nodeId 稳定性（FNV 结构路径） |
| P1 | gox-core `gxcore.Analyze` + `Semantics.*`：复用 Analysis/Bindings/typecheck 物化精确边 | 对拍 `goxlsp.Session` 的 definition/references/hover 输出一致 |
| P2 | framework/runtime-go 新增 `gx` adapter：import gxcore，产出 Snapshot（languageId=6）+ 语义响应 | Go 单测 + Snapshot SHA256 字节守卫 + 本地对象树零 IPC |
| P3 | gox-lsp 改调 gxcore 统一核心（§4），删除两套符号表近似 | 现有 spec_capabilities/e2e 测试全绿，行为不变 |
| P4 | idea-plugin 依赖 framework，`.gx` 走 byId PSI + 语义 RPC；移除假 PSI 与按名扫描 | ParsingTestCase（§3）全绿 + 平台测试 hover/跳转/引用 |

> **关键取舍**：核心（P0/P1）在 gox-core、桥梁（P2）在 framework，均独立可验证、不碰 idea-plugin；
> 建议先做 P0–P2 把统一核心与桥梁打通，再动 idea-plugin（P3/P4）。本文先完成设计，实现另行分批。

---

## 3. GX PSI 测试集设计（以 IDEA Go 插件为范本）

### 3.1 范本提炼（已通读源码）

JetBrains Go 插件测试集 `go-lang-plugin-org/go-lang-idea-plugin`，`testData/` 与 `tests/com/goide/` 对齐：

| 能力 | 测试类 | 范式 | ground truth / 标记 |
|---|---|---|---|
| 解析树 | `parser/GoParserTest` + `GoParserTestBase extends ParsingTestCase` | `super("parser","go",new GoParserDefinition())`；每用例 `doTest(true/false)` | `testData/parser/<Name>.go` + `<Name>.txt`（期望 AST 文本树，`PsiElement(...)`/`FUNCTION_DECL`/`BLOCK`…）；`doTest(false)` 测容错不崩；`skipSpaces()=true` |
| 跳转 resolve | `psi/legacy/GoLegacyResolveTestBase` + 7 子类（builtin/calls/composite/package/struct/types/vars…） | `findReferenceAt(offset).resolve()` 断言同一元素 | 内联标记 `/*ref*/`（引用点）、`/*def*/`（期望声明）、`/*no ref*/`（不可解析）；vars 子类 40+ 作用域/遮蔽用例；另 `doDirTest()` 跨文件包测试 |
| 查引用 usages | `GoFindUsageTest` | `myFixture.findUsages(el)` 取导航 offset 集合 | 内联 `/*usage*/` + `<caret>`；`assertSameElements(actual, expectedOffsets)` |
| 重命名 rename | `GoRenameTest` | `configureByText(before)` → `renameElementAtCaret(newName)` → `checkResult(after)` | before/新名/after 三段字符串；`doTestDoNotRename` 断言拒绝 |
| 文档 hover | `GoDocumentationProviderTest` | `DocumentationManager.findTargetElement` + `generateDoc` + `getQuickNavigateInfo` + url 拼串 | `testData/doc/<Name>.go` + `<Name>.txt` 期望文本，`assertSameLinesWithFile` |

关键：**容错用例 abundant**——GoParserTest 35 个用例里 19 个 `doTest(false)`（Recover/Incomplete/Error），专门测编辑中间态不崩。

### 3.2 GX 测试集结构（建议）

```
idea-plugin/src/test/
  kotlin/io/gox/idea/parser/
    GxParserTestBase.kt        # extends ParsingTestCase, super("parser","gx", GxParserDefinition)
    GxParserTest.kt            # doTest(true/false) 逐用例
  kotlin/io/gox/idea/psi/
    GxResolveTestBase.kt       # /*ref*/ /*def*/ /*no ref*/ 内联标记（照 GoLegacyResolveTestBase）
    GxResolveDeclarationsTest.kt # pub func/type/enum/struct field/短声明/参数/sig/let
    GxResolveShadowingTest.kt    # 同文件遮蔽、块作用域、For 循环变量
  kotlin/io/gox/idea/
    GxFindUsageTest.kt         # /*usage*/ + <caret>
    GxRenameTest.kt            # before/after
    GxDocumentationTest.kt     # .gx + .txt
  resources/testData/
    parser/<Name>.gx + <Name>.txt     # 期望 AST 树
    psi/resolve/<Name>.gx             # 内联标记
    doc/<Name>.gx + <Name>.txt
```

### 3.3 GX 用例清单（按语言特性映射，非臆造）

GX 语法来自 `gox-core/docs/language-spec.md` 与 README，用例逐条对标：

**解析树（parser）**——每特性 1 正例 + 关键容错：

| 用例 | 源码要点 | 期望节点 |
|---|---|---|
| `PackageAndImport` | `package main` + `import "fmt"` | `GX_FILE/PACKAGE_CLAUSE/IMPORT_LIST/IMPORT_DECLARATION` |
| `PubFunc` | `pub func Greet(name string) string {...}` | `FUNCTION_DECL/SIGNATURE/PARAMETERS/BLOCK` |
| `Enum` | `pub enum color { red, green }` | `ENUM_DECL/ENUM_MEMBER` |
| `StructType` | `type Point struct { X int }` | `TYPE_DECL/TYPE_SPEC/STRUCT_TYPE/FIELD_DECL` |
| `SigAndLet` | `sig n = 0` / `let x = 1` | `SIGNAL_DECL/LET_DECL` |
| `Jsx` | `view := <div class="x">hi</div>` | `JSX_ELEMENT/JSX_ATTRIBUTE/JSX_TEXT` |
| `ForEach` | `<For each={xs}>{x => <Item/>}</For>` | `JSX_FOR/EXPR` |
| `Lambda` | `f := x => x + 1` | `LAMBDA_EXPR/PARAMETERS/BLOCK` |
| `TemplateString` | `` `hi ${name}` `` | `TEMPLATE_STRING/INTERPOLATION` |
| `TypeGuard` | `if v is int {...}` | `IF_STATEMENT/TYPE_GUARD` |
| `ErrorPropagation` | `x := mayFail()?` | `ERROR_PROP_EXPR` |
| `UnionType` | `func f(v int | string)` | `UNION_TYPE` |
| `RecoverIncomplete*` | 未闭合 JSX/模板串/括号 | `doTest(false)`，只断言无 PsiErrorElement 崩溃 |

**跳转 resolve（对标 GoLegacyResolve 七类）**：

| GX 类 | 覆盖 |
|---|---|
| `GxResolveDeclarationsTest` | pub func 调用→声明、type 引用→声明、enum 成员→声明、struct 字段、短声明 `:=`、函数参数、`sig`/`let` |
| `GxResolveShadowingTest` | 局部变量遮蔽全局、块内 sig 遮蔽、`For` item 变量作用域 |
| `GxResolveCrossFileTest` | 跨 `.gx` 文件包符号（对应 `doDirTest`） |

**查引用 / 重命名 / 文档**：以 `pub func Greet`、enum 成员、struct 字段为对象，各 3–5 例；文档测试打 `gox-lsp` 真实签名（如 `func(a ...any)(n int, err error)`）与本地声明两类。

### 3.4 ground truth（关键——统一到 gox-core 单一核心）

两层 ground truth 都锚定 **gox-core 统一核心**，LSP 与 PSI 测试共享它，避免"两套基准/错题集"：

1. **结构层（解析树）**：ground truth = **gox-core `gxcore.Parse` 的统一 AST**（经 framework 桥接 →
   Snapshot → `NativeAstBuilder` → 原生 PSI）。`.txt` 期望树由这棵树导出，任何 parser 改动都要更新
   `.txt`（与 Go 插件同款）。因为 AST 只有一份，LSP 的语法树与 PSI 的测试树天然一致。
2. **语义层（resolve/refs/hover）**：ground truth = **gox-core `gxcore.Analyze/Semantics.*`**（底层复用
   `compiler.Analysis`/`Bindings`/`internal/typecheck` 的真实类型图），而非 gox-lsp 手写的符号表近似。
   PSI 测试通过 framework 语义 RPC 消费它；gox-lsp 整改后（§4）也消费同一个核心——两侧语义同源，
   可直接对拍。这样即使 gox-lsp 当前不标准，测试集仍有可信基准，且整改后自动收敛。

---

## 4. gox-lsp 标准化：不标准点 + 参照物

### 4.1 已定位的不标准点（源码实证）

| # | 偏差 | 证据 | 影响 |
|---|---|---|---|
| 1 | 手写 JSON-RPC 类型 + 手写 `switch req.Method` 分发 | `internal/lsp/protocol.go`、`server.go:227-262` | 类型定义是"够用子集"（`InitializeParams.Capabilities struct{}` 空结构，忽略客户端能力）；新 method 要手写 |
| 2 | didChange 只取最后一个 `ContentChange.text` | `server.go:283-291`，声明 `textDocumentSync:1`(full) | full 同步下勉强合法，但 range 增量场景丢更新；不读 `rangeLength`/多 change |
| 3 | 位置编码靠 JSON round-trip 递归改写 | `position_encoding.go` `convertValueCharsToUtf16` marshal→unmarshal→walk | 每个响应两轮 JSON + 全树遍历，脆弱且慢；UTF-16↔字节列转换函数自研 |
| 4 | 语义基于符号表而非类型图 | `pkg/goxlsp/symbolmap.go`、`session.go` 注释"基于源码符号表" | 跨文件/类型推断能力弱；与 `gxcomplete` 的真实类型图两套实现。**整改方向：gox-lsp 改调 `gxcore.Semantics.*`（§2.1），与 PSI 同源** |
| 5 | 诊断 fast/deep 双轨 + 手写并发 writer | `server.go` `publishFastDiagnostics`/`scheduleDeepDiagnostics`/`writeMessage` | 非标准 pull diagnostics (`textDocument/diagnostic` 声明了却仍 push)；并发模型自研 |
| 6 | 两套 LSP 实现并存 | `pkg/goxlsp`（WASM/浏览器）+ `internal/lsp`（桌面） | 语义规则易漂移，同一语言两套行为 |

### 4.2 参照物

| 用途 | 参照物 | 为什么 |
|---|---|---|
| **标准 LSP 类型/协议库** | `golang.org/x/tools/internal/lsp/protocol`（gopls 用）或 `github.com/sourcegraph/go-lsp` | 完整 LSP 3.17 类型（`ClientCapabilities` 全字段、`TextDocumentSyncOptions`、`ID` 联合类型 marshal）、官方维护 |
| **位置编码** | LSP 3.17 `positionEncoding` 协商（默认 utf-16，可 utf-8/utf-32） | 标准做法是在 initialize 协商一次，全局按协商值编码，而非每响应 round-trip |
| **文档同步** | `TextDocumentSyncOptions` + 增量 `ContentChangeEvent.range` 应用 | 支持 range 增量，符合 IDE 实际行为 |
| **语义能力** | `gxcomplete`/`internal/typecheck`（gox-core 已有）+ gopls 的"类型图驱动语义"分层 | 复用已有真实类型图，消除符号表近似与两套实现漂移 |
| **诊断** | LSP 3.17 pull diagnostics（`textDocument/diagnostic` + `workspace/diagnostic`） | 声明了 pull 就走 pull，去掉手写 push 双轨 |

### 4.3 整改优先级（建议，非本轮实现）

0. **（最高）接入 gox-core 统一核心**：`pkg/goxlsp` 与 `internal/lsp` 的语义处理都改调
   `gxcore.Parse`+`gxcore.Analyze`+`Semantics.*`（§2.1），删除各自符号表——这一步同时消除
   "两套 LSP 漂移"和"符号表近似"，且与 PSI 测试集 ground truth 统一。是 §2 的 P3 批次。
1. **换标准协议库**：用 `x/tools/internal/lsp/protocol` 或 `sourcegraph/go-lsp` 替换手写类型，`InitializeParams` 支持客户端能力。
2. **位置编码协商**：initialize 定 `positionEncoding`，去掉响应侧 JSON round-trip。
3. **增量同步**：didChange 应用 range 增量。
4. **诊断收敛**：pull/push 二选一，去掉双轨。

---

## 5. 范围与边界（诚实）

- 本文是**设计**，本轮**不改任何仓库代码**。实现按 §2.3 批次推进，每批独立验证。
- idea-plugin 仓库不在本地工作区（GitHub 组织仓，且当前环境 clone/tarball 被 502 挡住，靠 GitHub API 逐文件读取源码）——P4 起需要先把 idea-plugin 拉到可写工作副本。
- gox-core 也不在本地工作区（当前读的是临时 clone）——P0 起需要把 gox-core 拉到可写副本，并在其 `go.mod` 暴露 `pkg/gxcore`。
- GX 语言规范仍 v0、语法可能调整，`.txt` 期望树需随规范版本同步维护（与 Go 插件同款成本）。
- 测试集 ground truth 统一锚定 gox-core 单一核心（结构层 AST + 语义层类型图）；gox-lsp 当前不标准，其整改（P3）与 PSI 测试同源收敛，不阻塞前期设计。
- 三个仓库（gox-core / remote-psi-framework / idea-plugin）需相邻放置、跨仓引用，工程协调成本较高。
- **统一 AST 是新增工作量**：gox-core 现只有扁平 Token 流、无层级 AST；`pkg/gxcore.Parse` 需要新写结构 parser，这是 P0 的主要内容，也是"一份核心服务 LSP+PSI"的前提。

## 6. 待用户确认的开放项

1. 实现顺序：建议先 P0/P1/P2（gox-core 统一核心 + framework 桥梁，独立可验证、不碰 idea-plugin）；确认后我按顺序推进。
2. 工作副本：gox-core / idea-plugin 都需拉到可写副本（放 `/workspace` 还是你指定路径）？
3. gox-lsp 整改（P3）纳入本轮还是单独立项？

---

## 7. 实施记录：P0–P2 完成（2026-12-09）

用户确认"按计划实施"后，完成 P0/P1/P2 三批，均独立验证、可回滚。**未碰 idea-plugin（P4）、未改 gox-lsp（P3）**。

### 7.1 落地结果

| 批次 | 仓库 | 产物 | 验证 |
|---|---|---|---|
| P0 | gox-core | `pkg/gxcore/{ast,nodeid,parse}.go`：Token 流→层级 AST，`NodeByID/Parent/Children` O(1)，FNV-1a 结构路径稳定 nodeId（与 framework `tree/nodeid.go` **同算法**，可跨 Snapshot 透传） | 结构 14 项 + 17 个真实 examples smoke；容错不崩（未闭合括号/JSX/模板串） |
| P1 | gox-core | `pkg/gxcore/semantics.go`：`Analyze` 复用 `compiler.Bind` 词法作用域 + `compiler.Analysis` 类型，物化 `refToDef/defToRefs` 精确边（by NodeID，非按名），`Resolve/References/Hover/SymbolAt` | 语义 6 项 + **goxlsp.DefinitionAt 对拍 2 项**；遮蔽/未解析/确定性断言 |
| P2 | framework | `runtime-go/gx/{snapshot,semantic}.go`：import gxcore → Snapshot（languageId=6, parserVersion=1）+ `semantic.Table`（精确边） | Snapshot SHA256 字节守卫、LocalTreeView 零 IPC、语义表精确边、词法作用域不串；framework 全量绿 |

**关键实测**：gxcore AST 22 项测试全绿；gx adapter 5 项全绿；gox-core 全量 `go test ./...`（含 internal/lsp、compiler、typecheck）绿；framework 全量绿；byId 回归 16/16；Phase6 跨进程 17/17。

### 7.2 Go 版本鸿沟决策（重要）

- **事实**：gox-core 要求 go 1.27；framework 原 go 1.21。实验证明 go1.21 主模块**无法** import go1.27 依赖（`GOTOOLCHAIN=auto` 也不自动升级主模块）。
- **决策**：framework `runtime-go/go.mod` 升级到 `go 1.27 / toolchain go1.27.4`，用 **pseudo-version** `github.com/robertpanvip/gox-core v0.0.0-20261209072032-884e7a32bbb5` 正式依赖（非本地 replace，远端 CI 可复现），新增 `go.sum`。
- **配套**：沙箱注入 `GOTOOLCHAIN=local`，24 个调用 `go build/run/test` 的脚本统一在 shebang 后加 `export GOTOOLCHAIN=auto` + `export GOSUMDB=sum.golang.org`（工具链已缓存，无网络依赖）。已验证 byId/Phase6 脚本正常。
- 语言核心仓保留 go 1.27（语言规范明确要求），未降级。

### 7.3 提交

- gox-core：`884e7a3`（`pkg/gxcore` 7 文件，1793 行），已推 `origin/main`。
- framework：本仓提交，已推 `origin/research/pk-builder-native-ast`。

### 7.4 仍待办（P3/P4，本轮未做）

- **P3**：gox-lsp 改调 gxcore 统一核心，删两套符号表近似（§4）。
- **P4**：idea-plugin 依赖 framework，`.gx` 走 byId PSI + 语义 RPC；移除假 PSI 与按名扫描；落 §3 测试集（ParsingTestCase / resolve / usages / rename / doc）。需先解决 idea-plugin 工作副本（当前 clone 被 502 挡，靠 API 逐文件读）。

---

## 8. 实施记录：P3 完成（2026-12-09）

### 8.1 落地结果（gox-core 仓）

P3 把两套 gox-lsp 的**本地定义/悬停语义**改调 gxcore 统一核心，消除 `SymbolMap.At()`
「按名字取首个」的近似（无法处理遮蔽/同名）。新增位置查询门面，消费者同源：

| 改动 | 文件 | 说明 |
|---|---|---|
| 新增位置查询门面 | `pkg/gxcore/query.go` | `NewQuery(src)` 建 AST+Semantics；`Definition/Hover/References(line,byteCol)` 把 LSP 坐标落到 NodeID，经 `Semantics` 精确边回答；`resolveDefID` 声明锚点上溯父声明；未解析引用返回 nil 供类型图兜底 |
| 位置取展示文本 | `internal/lsp/symbolmap.go`、`pkg/goxlsp/symbolmap.go` | 新增 `DeclAt(line,col)`：gxcore 定位到声明后按位置取富 Detail/Doc，不再用 `At()` 按名近似 |
| goxlsp 接入 | `pkg/goxlsp/session.go` | `Session.gxq` 随 SetSource 重建；`DefinitionAt`/`HoverAt` 本地符号优先 gxcore，std/外部回退符号表 + 类型图；抽出 `hoverMarkdown` |
| 桌面 LSP 接入 | `internal/lsp/server.go` | `document.GX` 惰性构建；`definition()`/`hover()` 在 std typed 路径后走 gxcore，再回退符号表 |
| 对拍迁移 | `pkg/goxlsp/gxcore_parity_test.go` | 因 goxlsp→gxcore 依赖，对拍测试从 gxcore 包移到 goxlsp 包（`gxcore` 内测包不能反向 import 造成环）|

### 8.2 验证

- 新增 `pkg/gxcore/query_test.go` 5 项：**遮蔽用例**（局部 `x :=` 应胜过包级 `var x`，旧符号表按名首个会跳错）、定义/悬停/反向引用/越界。
- 新增 `internal/lsp/p3_gxcore_test.go` 2 项桌面集成：遮蔽跳转、同名调用点跳转。
- **gox-core 全量 `go test ./...` 绿**（含 internal/lsp、compiler、typecheck、runtime）；`spec_capabilities`/`e2e` 行为不变。
- 未改补全/大纲/rename 的词法逻辑（它们不是「按名字解析」的语义导航，保留富展示文本）；精确边仍是唯一 resolve 权威。

### 8.3 提交

- gox-core：`P3` 提交（本轮），待推 `origin/main`。

### 8.4 仍待办（P4）

- **P4**：idea-plugin 依赖 framework，`.gx` 走 byId PSI + 语义 RPC；移除假 PSI 与按名扫描；落 §3 测试集。idea-plugin 工作副本已通过 codeload tarball 取得（`/workspace/idea-plugin`），无 `.git`（tarball），需 `git init` 后接 framework。

---

## 9. 实施记录：P4 framework 侧 GX 服务 + IDEA 接线（2026-12-09）

### 9.1 framework Go 服务（`remote-psi/runtime-go`）

GX 语言服务落地为 tsgoserver 的 GX 对应物，但**不拉外部 LSP**——语义全部来自
gox-core 统一核心。新增/改动：

| 文件 | 说明 |
|---|---|
| `gx/service.go` | `gx.Service`：每文档持 gxcore.Query + semantic.Table + Snapshot；`OpenDocument` 发布 Snapshot(languageId=6) 并建精确边；by-ID 主路径 `ResolveNodeID/FindUsagesNodeID/RenameNodeID/HoverNodeID` + 位置兜底 `Definition/Hover/References`；新增 `Meta/Source` |
| `gx/service_test.go` | 8 项：Open/解析/引用/重命名/hover/位置查询/语义 token/**遮蔽回归**（局部 x 胜包级 x） |
| `semantic/symbol.go` | `Table.SymbolByID(nodeID)`：by-ID 架构下取符号 UTF-16 区间 |
| `cmd/gxserver/main.go` | JSON-line over TCP（首行 PORT），**对齐 TcpSemanticRpcClient 的 wire 契约** |
| `cmd/gxserver/main_test.go` | 固化 ABI：`targetNodeId`/`documentId`-only FIND_USAGES/`hover.contents` |
| `cmd/gxserver/wire_e2e_test.go` | 起真实子进程走完整 wire（OPEN→FIND_USAGES→RESOLVE→HOVER→RENAME→SHUTDOWN） |

**关键 ABI 发现（实测）**：FNV nodeId 常 > 2^53，wire 上必须当**无符号十进制字符串**
传输（客户端本就如此）；Go 侧 `flexUint64` 解析、typed response 读出，避免 float64 丢精度。
gxserver 的 `DIAGNOSE/COMPLETE` 返回 ok+空数组以保住 prefetch 链路。

提交：`6e32cc3`（服务落地）、`334c69f`（wire 契约对齐 + E2E），均已推 origin。

### 9.2 IDEA 插件接线（`idea-plugin`）

可行性 spike 先行：把 framework 编译产物打 `lib/remote-psi-runtime.jar`，idea-plugin
`compileKotlin` 成功解析 `NativeAstBuilder/ByidTreeService/RemotePsiContext/TcpSemanticRpcClient`。

| 文件 | 说明 |
|---|---|
| `framework/GxDocumentIdentity.kt` | uri → 稳定 FNV-1a documentId/snapshotId + snapshot 路径（纯逻辑，可单测） |
| `framework/GxSemanticService.kt` | gxserver 子进程装配（对齐 TsgoSemanticService）：每文档一个 `TcpSemanticRpcClient` + 后台预取；`-Dgx.semantic.server/-Dgx.semantic.out` 配置，未配置 disabled 零副作用 |
| `framework/GxFileViewProviderFactory.kt` | `.gx` 打开时同步 open gxserver 发布 Snapshot → 读 Snapshot → `NativeAstBuilder.buildFromSnapshot` 建真实 PSI → byId 绑定 + RemotePsiContext 注入 → `NativeFileViewProvider` |
| `framework/GxFrameworkBridge.kt` | framework API 接入门面 |
| `framework/GxDocumentIdentityTest.kt` | 4 项纯逻辑测试（id 稳定/非零/区分、路径约定） |
| `build.gradle.kts` | `implementation(files("lib/remote-psi-runtime.jar"))`；实测 `buildPlugin` 会把该 jar 打进 `lib/` |
| `plugin.xml` | 注册 `GxFileViewProviderFactory`(GoX)、`GxSemanticService`(APP)、`RemotePsiBridge`(PROJECT) + framework 的 RemotePSI 语义 provider（goto/hover/usages/rename/semantic highlight/结构/折叠/括号/补全）；**移除按名扫描的 referenceContributor/symbolReferenceProvider**（源码与单测保留但不再注册） |

**设计要点**：原生树元素统一携带 `RemotePSI` 语言，故 framework 11 个 provider 自动生效；
Kotlin 侧零语言语义，只经 `RemotePsiContext` 读 gxserver RPC。未配置 gxserver 时工厂返回
null → 回退 lexer-only 树 + 词法高亮（可降级，不破坏无后端行为）。

**验证边界（诚实）**：`compileKotlin/compileTestKotlin/processResources/buildPlugin` 全绿；
`GxDocumentIdentityTest` 4/4；插件 zip 含 framework jar。**IDEA 平台测试无法在沙箱运行**
（test runtime `bundledModule:intellij-platform-test-runtime` 解析失败 + 无 X11），故 §3 的
ParsingTestCase/resolve/usages/rename/doc 平台测试需在有完整 IDEA 测试框架的环境执行。

### 9.4 测试集落地（§3 的适配）

P4 采用「外部 gxserver + framework 原生树」架构，`.gx` 不再由本地 `GxParserDefinition`
产出语义树，故 §3.2 的 `ParsingTestCase`（直接喂 ParserDefinition）**不适用于本架构**。
按 §3.4「ground truth 锚定 gxcore」的原则，测试集改为三层，均可运行：

| 层 | 测试 | 覆盖 §3 能力 | 位置 |
|---|---|---|---|
| 结构层 | `gxcore.Parse` AST 逐节点断言 + Snapshot SHA256 字节守卫 + 本地对象树零 IPC | parser（结构） | gox-core `query_test.go` / framework `gx_test.go` |
| Go wire 层 | `TestClientWireContract` + `TestWireEndToEnd`（真子进程完整 wire） | 协议 ABI | framework `cmd/gxserver` |
| JVM RPC 层 | `GxSemanticRpcTest`：**真 TcpSemanticRpcClient 连真 gxserver**，覆盖 resolve/findUsages/rename/hover/semanticTokens | resolve / usages / rename / doc(hover) | idea-plugin `framework/GxSemanticRpcTest.kt` |

`GxSemanticRpcTest` 用 `-Dgx.test.server=<gxserver>` 启用（未配置 skip，CI 安全）；本轮
实测 **1/1 通过**。`GxDocumentIdentityTest` 4/4 通过。这补上了 Go 侧模拟客户端 E2E 覆盖
不到的「Java 具体客户端 + wire 契约」边界——即 IDEA 插件真实消费路径。

**平台层（ParsingTestCase / inline 标记 resolve / DocumentationProvider）**仍需完整 IDEA
测试框架环境（沙箱因 test runtime 解析失败 + 无 X11 无法跑），保留为后续 CI 补项；
其语义基准已由上述三层可运行测试覆盖。

**修复的真实 bug**：framework `build_main_kotlin.sh` 的 javac 未加 `--release 21`，
JDK25 编出 v69 字节码，Java 21 IDE 加载 framework jar 会抛 `UnsupportedClassVersionError`。
已加 `--release 21` 重编（TcpRpcChannel v65）并重打包 jar（92dc03d）。

### 9.5 提交汇总

- **gox-core**：`a3223e5`（gxcore by-ID 查询）。
- **framework**（`research/pk-builder-native-ast`）：`6e32cc3`（GX 服务）、`334c69f`（wire 对齐+E2E）、`47327ab`（文档）、`92dc03d`（SYMBOLS + Java21 兼容）。
- **idea-plugin**（`feat/p4-framework-bypass`）：`c7a2b08`（接线）、`167ea90`（JVM RPC 测试 + jar 重打包）。

### 9.6 仍待办（P4 收尾）

- 真实 IDE 冒烟：配 `-Dgx.semantic.server=<gxserver> -Dgx.semantic.out=<dir>` 打开 .gx 验证 hover/跳转/引用（本沙箱无 GUI，无法执行）。
- 平台层 PSI 测试（ParsingTestCase / inline 标记）在完整 IDEA 测试框架 CI 上补跑。
- idea-plugin 分支 `feat/p4-framework-bypass` 待合入 `main`（已推送远端，可发 PR）。

---

## 10. LSP 测试集扩充：对标 gopls / Go IDEA 插件（2026-12-09）

用户指出「LSP 测试远远不够」，要求把 gopls 的 LSP 测试用例、Go 语言 IDEA 插件的
PSI 测试作为参照。本轮拉取两份权威资产并据此补测，**顺带发现并修复一个真实 bug**。

### 10.1 参照物（已拉取到 /tmp，浅克隆仅测试目录）

| 来源 | 仓库路径 | 范式 | 关键场景 |
|---|---|---|---|
| gopls marker | `golang/tools` `gopls/internal/test/marker/testdata/{definition,references,rename,hover,highlight}` | txtar + 行内 `//@def("tok",...)` / `refs("tok",...)` / `hover` / `rename(old,new,diff)` / `renameerr` | 15 个 definition 文件、21 个 references、30+ rename、9 highlight；含遮蔽（references/shadow.txt）、nearby 指针（`*T` 的 `*` 跳 T）、负向（光标落非标识符处必须 miss）、rename diff 期望 |
| Go IDEA 插件 | `go-lang-plugin-org/go-lang-idea-plugin` `tests/com/goide/{rename,psi,type}` | `<caret>` + `/*usage*/` 期望位置 + rename before/after 三元组 | GoRenameTest（匿名字段/别名/导入限定符/label）、GoFindUsageTest（findUsages 位置集合）、GoTypeResolveTest（type switch/range/slice 推断） |

### 10.2 GX 版 marker 测试集（落地为 Go 表驱动，ground truth 在 gxcore）

新增三个 `marker_test.go`，复用同一批场景：

| 文件 | 层 | 覆盖 |
|---|---|---|
| `gox-core/pkg/gxcore/marker_test.go` | ground truth（位置→语义门面） | def/hover/refs/miss marker harness；遮蔽（内层+两层嵌套）、参数、方法、enum 成员、声明锚点、多处调用、UTF-8 字节列、references 遮蔽隔离 |
| `gox-core/pkg/goxlsp/marker_test.go` | 浏览器 LSP 消费层 | definition 遮蔽/参数、hover 遮蔽、miss、references 遮蔽隔离 + 声明反查 |
| `gox-core/internal/lsp/marker_test.go` | 桌面 LSP 消费层 | definition/hover 对标 + references 遮蔽隔离 |

harness 解析行内 `//@def(tok,wantLine,wantCol[,nth])` / `hover` / `refs` / `miss` 标记，
按 UTF-8 字节列定位光标，逐条断言——与 gopls marker 的「标记即期望」思路一致。

### 10.3 发现并修复的真实 bug：references 未按词法作用域隔离

**现象**：对标 gopls `references/shadow.txt`，遮蔽局部符号的引用查询在两套 LSP 上
行为错误——桌面 LSP 返回**空**，与 gxcore 精确边（应命中内层唯一引用）漂移。

**根因**：P3 只把 definition/hover 改走 gxcore 精确语义边；`references` /
`documentHighlight`（桌面 `actions.go`）与 `goxlsp.ReferencesAt`（浏览器 `navigation.go`）
仍走旧类型图 `typecheck.Importer.References`，是「按类型图坐标回投」路径，遮蔽局部
变量在该路径下无引用结果。

**修复**（与 P3 definition/hover 同源策略）：
- 本地符号：`gxcore.Query.References(line,byteCol)` 走精确 def→refs 边（词法作用域隔离）；
  `includeDeclaration` 时用 `Definition` 结果补声明位置。
- std/外部符号：保留类型图回退（`TestReferencesDesktop` 的 fmt.Sprintf 跨包场景仍绿）。
- 桌面 `internal/lsp/actions.go:references` + 浏览器 `pkg/goxlsp/navigation.go:ReferencesAt`。

**验证**：新增 `TestDesktopMarkerReferences` / `TestLspMarkerReferencesShadowing` 守门；
遮蔽局部 x 的引用精确落在内层唯一引用行，不再混入包级/更内层同名符号。
gox-core 全量 `go test ./...` 绿（FAIL 0）。

### 10.4 仍可继续扩充（对齐 gopls 完整度）

- rename 负向测试（`renameerr`：重命名 `_` / builtin / 同名）尚未在 LSP 层落地。
- nearby 指针查询（`*T` 的 `*` 跳 T）、type switch/range/slice 类型推断属类型图层能力，
  gxcore 精确边不覆盖，需 GX 编译器类型信息成熟后补。
- 跨文件/跨包 references（gopls crosspackage.txt）依赖 GX 多文件语义索引，后续补。

### 10.5 续：rename 对标暴露的第二个真实 bug（2026-12-09 晚）

继续补 §10.4 待办时，对标 gopls `rename/basic.txt` + `references/shadow.txt` 又发现并修复一个
**比 references 更严重的 bug**：

**现象**：rename 局部遮蔽变量 `x`（`x := 7`）时，把包级同名 `var x` 及其他作用域的 `x`
一起改掉——会损坏用户代码。（探索测试实测：一次 rename 误改 4 处，横跨 3 个作用域。）

**根因**：rename 走的是 `symbolMap.At` + `findIdentifierEdits`（纯按名全局替换）与
`workspaceRename`（类型图），与 references 一样没接 gxcore 精确语义边。

**修复**：
- gxcore 新增 `Query.RenameTargetAt(line,byteCol)` → `RenameTarget{Name, DeclRange, RefRanges}`：
  声明锚点 + 词法作用域内解析到同一 NodeID 的全部引用，同名不同作用域不混入。
- `internal/lsp.rename`：本地符号（非 enum 成员）优先走该精确目标生成 TextEdit；
  新旧同名返回空编辑（gopls renameerr 语义）；enum 成员多拼写逻辑与 std/外部符号保留回退。
- 守门测试 `TestRenameMarkerShadowing/FromReference/SameName` + gxcore 层 `TestGxMarkerRenameTarget*`。

**nearby 指针 gap 确诊**（gopls `definition/nearby.txt`：`*T` 的 `*` 跳 T）：
实测 GX AST 把 `var _ *T` 整体建成名为 `_` 的声明节点，类型标注中的 `T` **未建成
NIdentExpr 引用节点**，光标在 `*` 上会命中覆盖该偏移的 `_`/外层 `f`。这是编译器层
「类型标注建引用边」能力缺失，非 LSP 门面问题；已加 `TestGxMarkerNearbyStarKnownGap`
（t.Skip + 明确原因）守门，待 GX parser/semantics 支持类型位置建节点后激活。
不在本轮擅自改编译器语义。

**提交**：gox-core `a634075`。全量 `go test ./...` 绿（32 包，FAIL 0）。

### 10.6 续：documentHighlight 漏改 bug（2026-12-09 晚）

继续补 §10.4 对标 gopls `highlight/*.txt` 时发现 **references 修复时的漏改**：
§10.3 根因诊断明确写了 `references / documentHighlight` 都走旧类型图，但修复落地
只改了 `references`（桌面 `actions.go:references` + 浏览器 `navigation.go:ReferencesAt`），
**`documentHighlight` 一直留在 `navCompile + in.References` 的类型图回投路径**。

**现象**：对标 gopls `highlight.txt`/`references/shadow.txt`，遮蔽局部变量 x 的
`documentHighlight` 返回**空**（类型图回投无法解析遮蔽局部符号），从引用发起也返回空；
与已修的 references/definition/hover 的 gxcore 精确边行为漂移。

**修复**：`internal/lsp/actions.go:documentHighlight` 本地符号优先走 gxcore 精确边——
`Definition` 拿声明锚点标 `write(3)`，`References` 拿精确引用标 `read(2)`（对标 gopls
`highlight_kind.txt` 的 write/read 语义）；gxcore 未解析的 std/外部符号保留类型图回退。
守门测试 `document_highlight_marker_test.go`：`TestDesktopMarkerDocumentHighlightShadowing`
（遮蔽只高亮内层声明+唯一引用，kind 分别 3/2）、`FromReference`（从调用发起含声明+全部
引用）、`Miss`（关键字处空）。**测试先于修复编写**，实测三个测试在旧实现下 2 红 1 绿，
修复后 3 绿。

> 说明：gopls 的 highlight 还含控制流符号（for/break/continue/label）与字段复合字面量
> 的 text/write 细分，属 GX 编译器语义层能力，gxcore 精确边不覆盖，待类型图成熟后补；
> 本轮聚焦」编辑器符号高亮」主路径（变量/函数/参数/遮蔽），与 references/rename 同源。

**提交**：gox-core `14fbbf2`。全量 `go test ./...` 绿（37 包，FAIL 0）。

### 10.7 续：rename 负向 bug（gopls renameerr，2026-12-09 晚）

继续补 §10.4 剩余的 rename 负向测试（gopls `rename/basic.txt` errors.go：`_`、
`append`/`nil` builtin、数字字面量）——**实测 4 类全部失败，且是"损坏用户代码"级 bug**。

**现象**（探索测试实测）：
- rename `_` → 把全文所有 `_`（含 `_ = x`）改成新名；
- rename 内建 `nil` / `append` → 按名全局替换误改多处；
- 光标落在数字字面量 `1` 上 → 把 `1` 当标识符改掉（因 `isIdentByte` 含 `0-9`）。

**根因**：这些符号在 gxcore 里是未解析引用（`Definition==nil`），rename 落到
`wordAtPos + findIdentifierEdits` 按名全局替换兜底，而该兜底只挡关键字
（`isGoKeywordLocal`），没挡 `_`/builtin/非标识符。

**修复**（`internal/lsp/server.go:rename` 入口词法守卫，早于 gxcore 精确路径）：
- `_` → `can't rename "_"`；
- 空词 / 首字符非标识符（`isIdentStart`，数字不算）→ `no identifier found`；
- builtin 名单（`isBuiltinIdent`：内建函数/类型/常量，与 check.rules 的
  `isBuiltinType` 一致）→ `built in and cannot be renamed`。

**关键陷阱——不能名单误伤遮蔽**：初版用纯名单拒绝，把用户合法的
`len := 5` 遮蔽变量也拒了（gopls 允许重命名被遮蔽的内建名）。改用
`gxcore.Definition` 判定：`def.Name == guardWord` 才算真正同名遮蔽、放行。
此处**不能只判 `def != nil`**——GX AST 把 `var x = nil` 整段建成覆盖较宽的声明
节点，光标在 `nil` 上会命中 `x` 的声明（与 nearby gap 同类现象），`def.Name=x != nil`
仍须拒绝。

**守门测试** `renameerr_marker_test.go`：`TestRenameErrBlankIdentifier/BuiltinAppend/
BuiltinNil/NonIdentifier` + 反向 `ShadowedBuiltinAllowed`。测试先于修复编写，实测
旧实现 4 红、修复后全绿，原有 3 个 rename 测试无回归。

**提交**：gox-core `31de5f7`。全量 `go test ./...` 绿（37 包，FAIL 0）。

**§10.4 待办至此全部落地**。剩余 gap 均属编译器/类型图层能力，需 GX 语义成熟后补：
nearby `*T`、跨文件/跨包 references、控制流符号高亮、复杂类型推断。

### 10.8 推进编辑器类型信息：激活 nearby `*T`（2026-12-09 深夜）

用户要求推进编辑器类型信息、激活 skip 的 nearby 测试。本轮从编译器层补齐，**不动
编译器语义**——探查证实 `compiler.Bind` 已为 `type T` 建 `BkType` 绑定且 `ResolveAt`
能在类型位置解析（含 `*` 偏移），缺口全在 gxcore parser 未建节点。

**两层 parser 缺口**（TDD：先去 skip 实测红——光标在 `*` 命中 `_` 声明）：
1. `parseSimpleDecl` 对 `var _ *T` 的类型标注 `*T` 完全未建节点 → 新增
   `parseTypeAnnotationRefs`，为类型名建 NIdentExpr 引用节点（支持 `T`/`*T`/`[]T`/
   `pkg.T`/`map[K]V` 形态，取最后一个标识符为类型名）。
2. `parseType` 的 struct/interface 与简单别名分支都没建类型名锚点 → `declByOffset`
   建不起来，**导致所有 `type T` 的引用跳转都失效**（比 nearby 更广）；补建类型名
   NIdentExpr 锚点后一并修复。

**编辑范围与跳转范围分离**（对标 gopls：跳转用语义对象、编辑用 token 位置）：
- 初版让类型引用节点范围含 `*` 以支持 nearby，但实测 LSP rename `var b *T` 会把
  `*T` 整段替换成 `Foo`（丢失指针语义）——真实 bug。
- 修正：节点范围**精确覆盖类型名 T**（rename/references 编辑精确），nearby 跳转由
  `Query.nodeAt` 的 `typeRefAfterStar` 邻近查找单独处理——仅当光标正落在 `*` 且其
  后紧跟父为声明节点的 NIdentExpr 时返回类型名（乘法/解引用父节点非声明，不误伤）。

**守门测试**：gxcore `TestGxMarkerNearbyStar`（激活，原 skip）+ `TestGxMarkerTypeAnnotationRefs`
（简单/指针`*`/指针`T`/切片/包限定）；桌面 LSP `TestDesktopDefinitionNearbyStar` +
`TestDesktopRenameTypeAnnotationPrecise`（编辑 range 精确 [7,8) 不含 `*`）；PSI 侧
framework `TestServiceDefinitionNearbyStar`（gx.Service.Definition 端到端）。
`TestNodeIDStable`/`TestNodeIDUnaffectedByOtherInsertion` 确认 nodeId 稳定。

**依赖升级**：framework `runtime-go/go.mod` pseudo-version 升级
`a3223e5` → `dfad8988e3d5`，使 PSI/gxserver 吃到新 parser。

**提交**：gox-core `dfad898`；framework `0425afe`（依赖升级 + PSI 守门 + 本节文档，
全量 26 包绿）。两边均全量绿（gox-core 37 包）。

### §10.9 跨文件 / 跨包语义（P5）

用户要求补齐跨文件、跨包 references 与控制流高亮。本节落地**跨文件**部分；走
"核心写 gox-core、LSP 与 PSI 共用"的既定架构，不新造 PSI 专用索引。

**gxcore.Workspace**（`pkg/gxcore/workspace.go`）：把「同 package」的多份文档按插入
顺序拼接成一份虚拟源码，在其上建单个 Query，再把查询结果（全局行号/偏移）映射回
各自的 `(uri, 局部行, UTF-8 字节列, UTF-16 偏移)`。关键依据：prototype 实测
`compiler.Bind` 吃拼接 tokens 后把所有 binding 放同一包作用域，`ResolveAt` 能解析
到别的文件声明的包级符号；同名局部仍按各自函数/块作用域隔离（遮蔽正确）。**按
package 声明分组**，不同包各自建组、绝不合并——避免把 main 与 foo 拼成一个作用域
产生误解析。复用 Parse/Analyze/Query 全部精确边逻辑，不做按名全局扫描。

**一个回退陷阱**：`Query.References` 对未解析符号（std/外部）返回 nil、对"已解析
但无引用"返回空 slice；Workspace.references 必须透传 nil，否则吞掉 LSP 侧 std
类型图回退路径。

**LSP 接入**：Server 加 `gxWorkspace()` 惰性缓存（文档集合/内容变化 wsStamp++ 失效）；
`definition`/`references` 改走 Workspace 精确边（单文档时退化为原 Query，零行为回归）；
`workspaceRename` 从旧 typecheck 多文件类型图改为 Workspace 精确边——声明 + 同包引用
全纳入，遮蔽由词法作用域隔离，负向符号（_/builtin/数字）仍落主流程词法守卫报错。
单文档 rename 仍走主流程完整逻辑（含 enum 特殊形态）。

**PSI 接入**：`gx.Service` 加 `DefinitionCrossFile`/`ReferencesCrossFile`/
`RenameCrossFile`，返回带文件 URI 的 `FileDefOut`/`FileRefOut`/`FileTextEditOut`
（区间为文档内 UTF-16，由 `gxcore.FileLoc.UTF16` 提供）；`workspace()` 读锁下取文档
快照即释放、不缓存（PSI 请求频率低）。gxserver 新增扩展 op
`DEFINITION_XFILE`/`REFERENCES_XFILE`/`RENAME_XFILE`（result 带 `fileDefinition`/
`fileReferences`/`fileEdits`），不改现有 byId 契约。

**验证**（TDD，先确认旧实现返回空/单文档再修）：gxcore 6 个（跨文件 def/refs/
rename/遮蔽隔离/局部行映射/跨包隔离）；桌面 LSP 4 个（跨文件 def/refs/rename/
遮蔽不牵连）；PSI 3 个（Service 跨文件 def/refs/rename 端到端）。全量：gox-core 37 包、
framework 26 包绿。

**依赖升级**：framework pseudo-version `dfad8988e3d5` → `952522bf99dc`。

**提交**：gox-core `952522b`；framework `c78f966`（依赖升级 + PSI 跨文件 API +
gxserver 3 个 XFILE op + 本节文档）。

### §10.10 控制流符号高亮（对标 gopls highlight.txt）

**探查发现一个真实 parser bug**：`parseFor` 用 `matchBraceFrom` 找 body 的 `{`，
但 for header 里的分号（`for i:=0; i<10; i++`）被 `matchBraceFrom` 当语句边界提前返回，
导致**所有 for 循环体都没被解析**——body 内的 break/continue 落到外层 BLOCK，
NForStmt 的 end 异常。这是比高亮更基础的 AST 缺陷。

**修复与建边**：
- `parseFor` 改用 `matchForBrace`（跳过 header 分号、只在同一行找 `{`），body 正确纳入；
- 为 `for` 关键字建命名锚点 `NIdentExpr "for"`，为 `break`/`continue` 在
  `parseStatement` 建命名锚点（它们是关键字 `isKeyword=true`，不会被当变量引用）；
- 语义层新增 `ControlFlowLinks map[NodeID][]NodeID`：沿 parent 链把每个 for/break/
  continue 锚点归到**最近的 NForStmt**，同组互相链接、按源码序稳定化。这样内层
  break 只关联内层 for，不串外层（对标 gopls `highlightall(forDecl, brk, cont)`）。
- `Query.ControlFlowRange(line,col)` 返回光标处控制流符号所在循环的全部控制流区间；
  `documentHighlight` 在符号路径之前判定，命中则返回 kind=1（text）高亮。

**验证**：gxcore 3 个（单层 for/break/continue 三者互高亮、嵌套循环隔离、普通变量
不误命中）；桌面 LSP 2 个（break 触发 3 处 kind=1 高亮、内层 continue 不牵连外层
break）。全量 gox-core 37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `952522bf99dc` → `357789865640`。

**提交**：gox-core `3577898`；framework `eb3bf07`（仅依赖升级 + 本节文档）。

### §10.11 P6：跨包 selector 语义（import 符号跳转）

对标 gopls `definition/import.txt`：消费方 `import myfoo "mod.com/foo"` 后写
`myfoo.doFoo()`，光标在 `doFoo` 上应跨包跳到被导入包的 `pub func doFoo` 声明。
这是 §10.10 记录的最后一块 gap，遵循"核心写 gox-core、LSP 与 PSI 共用"，未动编译器语义。

**探查结论（关键依据）**：gxcore parser 把 selector `myfoo.doFoo()` 的两个标识符
各自建成 `NIdentExpr`；本包作用域 `ResolveAt("doFoo")=nil`（正是缺口），但左侧别名
`ResolveAt("myfoo")` 返回 `BkImport` 绑定、带 `ImportPath="mod.com/foo"`。目标包
`pub func doFoo` 有 `NPubModifier` + 名字锚点。所以跨包解析可完全复用语义层已有信息，
无需新建按名全局索引。

**实现（`gxcore.Workspace`）**：
- 每个 `wsGroup` 在建组时扫联合 AST，收集带 `NPubModifier` 的声明建 `pubDecls`
  表（导出原名 → 声明锚点/区间/Role）。只认 pub 声明——私有符号对导入方不可见。
- `crossResolve`：光标处 `selectorAt` 取 `(sel, alias)`，经 alias 的 `BkImport.ImportPath`
  末段映射到目标 package 的 group，在 `pubDecls[sel]` 定位声明。别名与默认包名都支持。
- 双向：`Definition/References/RenameTargetAt` 在调用点（`imp.Sym`）走 crossResolve；
  在**声明侧**则用 `pubDeclAt` + `selectorRefsTo` 收集所有导入方的 selector 引用
  （gopls "references on declaration" 语义）。`rename` 从任一侧发起都覆盖声明 + 全部导入方。
- 隔离：左侧必须是能解析到 `BkImport` 的标识符——局部对象的同名字段选择
  （`obj.doFoo`，obj 非 import）不误判为跨包。

**顺带修一个真实 parser bug**：`pub type X` 原先未被 parseDeclarations 识别（switch
只处理 `type` 与 `pub func`/`pub enum`），被当表达式解析、无 `TYPE_DECL`、无
`NPubModifier`，导致跨包类型（如 `myfoo.Thing`）导出完全失效。已补 `pub type` 分支，
加 `TestPubTypeDeclParsed` 守门。此前所有 `pub type` 的语义能力（含同包）都受影响，
一并修复。

**验证**：gxcore 10 个（别名/默认包名定义、私有不可见、类型 selector、调用点 refs/rename、
局部字段隔离、多导入方覆盖、声明侧 refs/rename、pub type 守门）；桌面 LSP 3 个
（跨包 definition/references/rename）；PSI 2 个（`Service.DefinitionCrossFile/
RenameCrossFile` 跨包）。全量 gox-core 37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `357789865640` → `989f142dee0c`。

**提交**：gox-core `989f142`；framework 本提交（依赖升级 + PSI 跨包测试 + 本节文档）。

点导入（`. "mod.com/foo"`）裸名跳转已在 §10.13 补齐。

### §10.13 P7：点导入裸名跨包语义

对标 gopls `definition/import.txt` 的 dot-import 场景：`import . "mod.com/foo"` 后
直接写 `doFoo()`，光标在裸名 `doFoo` 上应跨包跳到被导入包的 `pub func doFoo`。
这是 §10.11 明确留下的最后一块 import 相关 gap。

**探查结论**：`compiler.Bindings.scanImport` 有意跳过 `.` / `_` 导入
（`scope.go collectImportSpecs` 过滤），所以裸名在本包作用域无绑定可解析；
跨包 selector 的 `BkImport.ImportPath` 路径在这里不可用。但源码 token 流中
`import . "path"` 是显式声明，可据此建立「点导入路径 → 目标 package group →
pubDecls」映射，仍然不按名字全局扫描。

**实现（`gxcore.Workspace`）**：
- `wsGroup.buildGroup` 收集每份文档的 dot-import 路径（`dotImportPaths` 同时支持
  单条与 `import ( ... )` 分组形态）；被导入包的 `pubDecls` 表复用 §10.11 的导出锚点。
- `dotResolveAt`：取光标处裸名，先排除 selector 右侧（`obj.doFoo` 不误判），
  再排除已有本地绑定（短变量/参数/同包声明遮蔽优先）；遍历点导入路径找到唯一
  目标 pub 声明。两个点导入导出同名符号视为歧义，不跳转；私有符号不可见。
- `Definition/References/RenameTargetAt` 在点导入调用点走 `dotResolveAt`；
  在被导入包声明侧用 `dotImportRefsTo` 补上所有点导入方的裸名引用，双向覆盖。
- **顺带修两个真实 bug**：
  1. `import . "path"` 在单点形态下 alias 是 `Operator(".")`，旧 parser 只跳过
     `Ident` alias，导致 `IMPORT_SPEC` 完全丢失；已补 `isOp(j, ".")` 分支。
  2. `Query.nodeAt` 允许声明节点覆盖整个函数体，光标落在函数体内未解析调用
     （正是点导入裸名）时会命中外层 `func run` 并跳到 `run`；已限定声明节点
     只在名字锚点区间参与命中。两个 bug 都加了守门测试。

**验证**：gxcore 10 个（单条/分组点导入定义、私有不可见、类型裸名、调用点
refs/rename、声明侧 refs/rename、局部遮蔽、歧义、AST IMPORT_SPEC、selector 右侧
不误判）；桌面 LSP 4 个；PSI 2 个。全量 gox-core 37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `989f142dee0c` → `43bd776b38a3`。

**提交**：gox-core `43bd776`；framework 本提交（依赖升级 + PSI 守门 + 本节文档）。

§10.11 列出的三项 gap 至此全部关闭；最后两项见 §10.14。

### §10.14 P8：轻量类型图——跨函数返回值与跨包方法 receiver

目标：让 `t := makeThing()`、`var w f.Worker; w.work()` 这类调用拿到正确的
类型与方法声明，覆盖 gopls 对「跨函数返回值推断」与「接口/方法调用」的期望。

**探查结论（关键依据）**：`compiler.Bindings` 已经在 `bindLHS` / `calledFuncResult`
里推断了变量类型与函数返回值：短变量 `t := makeThing()` 的 `Binding.Type` 直接是
返回类型，`var w f.Worker` 直接是 `f.Worker`。缺口只在「类型名 → 方法声明」的边：
`Bindings.SelAt` 只查 struct 字段作用域，不覆盖跨包方法/接口方法。因此不需要重造
类型检查器——复用已有类型文本，只补轻量类型图。

**实现（`gxcore.Workspace`，`typelink.go`）**：
- 建组时对每个 `wsGroup` 扫描联合 AST：`type T` / `interface` / `struct` 建
  类型表；具名 receiver 方法 `func (t T) M()` 与接口内方法 `M()` 建
  `接收者类型 → 方法名 → 声明锚点` 映射。名字锚点复用 `NIdentExpr` / 方法节点本身，
  编辑区间严格等于标识符。
- `resolveTypeRef` 把绑定类型文本（`Thing`、`*Thing`、`f.Thing`）经 alias 的
  `BkImport.ImportPath` 映射到目标 package group 的类型；点导入裸名类型也支持。
- `resolveMethodCall` 从 `recv.Method(` 左侧接收者取 `Binding.Type`，解析到类型
  后查方法表；跨包方法必须带 `NPubModifier`，私有方法对导入方不可见。
- `Definition/References/RenameTargetAt/Hover` 对方法调用优先走类型图：本地符号表
  可能按方法名误解析到同名函数（接口实现场景的真实 bug），类型图按 receiver 精确
  匹配。声明侧用 `methodCallRefsTo` 收集所有导入方调用点，双向覆盖。
- **顺带修一个真实 parser bug**：接口内 `pub work()` 的 `pub` 原先被跳过而不挂到
  `NMethodDecl`，跨包可见性判定永远失败；已挂 `NPubModifier` 并加守门。

**验证**：gxcore 8 个（具名方法跨包定义、跨函数返回值推断、接口方法、私有不可见、
调用点 refs/rename 覆盖多导入方、声明侧 refs/rename、hover 类型）；桌面 LSP 2 个；
PSI 2 个。全量 gox-core 37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `43bd776b38a3` → `2e2b0f1dcee6`。

**提交**：gox-core `2e2b0f1`；framework 本提交（依赖升级 + PSI 守门 + 本节文档）。

---

### §10.15 P9：typeDefinition / implementation 收敛到 gxcore

**背景**：盘点剩余缺口时发现，尽管 definition/references/rename/hover 已收敛到
gxcore 统一核心，LSP 的 `typeDefinition` / `implementation` / `completion` /
`signatureHelp` 仍走旧 `internal/typecheck` + GOROOT 双引擎——与"核心写 gox-core、
LSP 与 PSI 共用"的架构纪律不符，且 PSI 侧完全没有对应接口。本轮先把最直接服务
跳转体验的前两项收敛到 gxcore。

**实现（`gxcore.Workspace`，`typednav.go`）**：
- `TypeDefinition(uri, line, col)`：光标在类型引用（`Thing` / `f.Thing`）直接返回类型
  声明；光标在变量/参数/返回值上取 `compiler.Bindings.Type`（已覆盖 var 标注、
  `t := makeThing()` 的函数返回推断）→ `resolveTypeRef` → 类型声明锚点。std/universe
  无本地声明返回 nil，LSP 回退 GOROOT 路径，零回归。
- `Implementations(uri, line, col)`：光标在接口类型名或接口方法名上定位 `typeDeclInfo`
  （kind=interface），轻量判定"接口方法名集合 ⊆ 候选类型方法名集合"，返回所有实现
  类型；签名级匹配留待完整类型图。非接口返回空。
- **顺带修一个真实隐藏 bug**：`buildTypeIndex` 判类型类别时只看 `NTypeDecl` 直接子节点，
  但 AST 层级是 `NTypeDecl → NTypeSpec → (NInterfaceType|NStructType)`，导致所有
  interface/struct 都被误判为 alias（§10.14 的 interface 场景因走 `enclosingInterface`
  沿父链查找而侥幸未受影响）。新增 `typeKindAt` 下探一层修正。

**LSP 接线**：`actions3.go` 的 `typeDefinition` / `implementation` 改为 gxcore 优先，
gxcore 命中即返回 Location/[]Location；未命中（std 接口如 io.Reader、GOROOT 真实路径）
回退原 typecheck 路径。

**PSI 接线**：`gx.Service` 新增 `TypeDefinitionCrossFile` / `ImplementationsCrossFile`，
`gxserver` 新增 `TYPE_DEFINITION_XFILE` / `IMPLEMENTATIONS_XFILE` 两个 op 与 response
字段；结果与 LSP 同源（gxcore.FileDef → UTF-16 Snapshot 区间）。

**验证**：gxcore 8 个（变量标注/类型引用/函数返回值 typeDefinition、std 回退 nil、
接口名/接口方法 implementation、非接口空）；桌面 LSP 2 个；PSI 2 个。全量 gox-core
37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `2e2b0f1dcee6` → `f7193426f588`。

**提交**：gox-core `f719342`；framework 本提交。

**剩余缺口**（更新盘点）：completion / signatureHelp 仍走 typecheck + GOROOT（未收敛，
且 PSI 无接口）；轻量类型图的别名展开、链式/字段 receiver、结构化 implements（按签名）、
`map[K]V`/`chan T`/泛型类型文本；同名包路径末段冲突（`a/util` 与 `b/util`）。

### §10.16 P10：别名展开与链式 receiver

**实现（`gxcore.Workspace`，`typelink.go`）**：
- `typeDeclInfo.aliasTo` 记录 `type A = B` 的目标类型文本；`resolveTypeRefDepth` 递归
  展开别名（带 `seen` 访问集合防环），别名目标在该声明所在 package 的上下文解析，
  跨包别名（`type MyThing = f.Thing`）正确落到目标类型。
- `typeDeclInfo.fields` 建 struct 字段名→类型文本表（第三遍扫 NFieldDecl）。
- `receiverTypeKeyAt` 统一解析 selector 左侧接收者，支持三形态：简单变量 `a.M()`、
  调用链 `makeThing().M()`（FuncResult）、字段链 `b.inner.M()`（字段类型表→递归）。
- **顺带修两个真实 bug**：标识符切片少算 `+1`（标识符起点 off-by-one）；新增别名字段
  时 struct 类型的 aliasTo 误取（仅 kind=alias 才取别名目标）。

**验证**：gxcore 5 个（别名 typeDefinition、别名方法 definition、字段链、调用链、负向
不误跳）；PSI 1 个端到端（别名 + 字段链走 DefinitionCrossFile）。全量 gox-core 37 包、
framework 26 包绿。

**依赖升级**：framework pseudo-version `f7193426f588` → `88dc7ce118c6`。

**提交**：gox-core `88dc7ce`；framework 本提交。

**剩余缺口**：completion / signatureHelp 仍走 typecheck + GOROOT（未收敛）；结构化
implements（按方法签名而非名字集合）；`map[K]V` / `chan T` / 泛型类型文本；同名包
路径末段冲突（`a/util` 与 `b/util`）。

---

### §10.17 P11：completion / signatureHelp 收敛到 gxcore（消除最后的双引擎）

**背景**：经过 P9（typeDefinition/implementation）后，LSP 仅剩 completion /
signatureHelp 仍完全依赖 `compiler.Compile` + `internal/typecheck` + GOROOT 磁盘视图，
PSI 侧也无对应接口——这是「核心写 gox-core、LSP 与 PSI 共用」纪律的最后一道裂缝。
本轮把用户包内的补全与实参签名收敛到 gxcore，std 场景保留回退，彻底做到「同一份
语义、两端共用」。

**实现（`gxcore.Workspace`，`editorapi.go`）**：
- `Completion(uri, line, byteCol)`：点号上下文定位 receiver，三形态——
  ① 包别名 `f.` → 被导入包 `pubDecls`（跨包 pub 成员）；
  ② 具名类型变量 `t.` → 类型方法表 `idx.methods[T]` + struct 字段 `td.fields`；
  ③ 点号后已敲前缀 `t.D` 仍能越过前缀定位点号。std/universe（`fmt.` 不在 workspace）
  返回 nil，交回 LSP typecheck + GOROOT，零回归。
- `SignatureAt(uri, line, byteCol)`：光标在 `(` / `,` 后向左反查被调函数，支持
  `f.Add(` 切到被导入包；用 `compiler.Bindings.FuncSigRaw` 给出参数类型与返回类型，
  顶层逗号计数算活动参数。Bindings 新增精确 `FuncParamCount(name)`（未收录返回 -1，
  空参返回 0），避免调用方猜测。
- 两者只产出语义结构（`CompletionItem` / `SignatureInfo`），不含 LSP/PSI 协议类型。

**LSP 接线**：`completion` / `signatureHelp` 改为 gxcore 优先，命中即返回；
未命中走原 typecheck + 符号表回退链，现有 std 测试（fmt./strings.Replacer/fmt.Sprintf）
全部零改动通过。

**PSI 接线**：`gx.Service` 新增 `CompletionAt` / `SignatureAt`，`gxserver` 新增
`COMPLETION_XFILE` / `SIGNATURE_XFILE` 两个 op；旧的占位 `COMPLETE` op 也接入 gxcore
补全，移除旧的 `Completions []struct{}` 空占位字段。结果结构与 LSP 语义同源。

**验证**：gxcore 9 个（类型方法/字段/包别名/前缀定位/std 回退、函数/方法签名、
实参位置/未知回退）；桌面 LSP 3 个；PSI 2 个。全量 gox-core 37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `88dc7ce118c6` → `43c530c0c58d`。

**提交**：gox-core `43c530c`；framework 本提交。

**剩余缺口**：结构化 implements（按方法签名而非名字集合）；`map[K]V` / `chan T` /
泛型类型文本；同名包路径末段冲突（`a/util` 与 `b/util`）；链式 receiver 的
completion（类型方法补全支持 `t.`，但 `b.inner.` / `makeThing().` 的补全未覆盖）。

---

### §10.18 P12：同名包路径末段冲突（ImportPath 精确身份）

**背景**：`pkgFromImportPath` 取 import 路径末段当包名，`a/util` 与 `b/util` 会落进
同一 `wsGroup`——pubDecls 互相覆盖、跨包 selector 跳错包、rename 串包。此前盘点列为
"工程上最容易踩坑"的剩余缺口，本轮关闭。

**实现（`gxcore.Workspace`）**：
- `WSDoc` 新增可选 `ImportPath`；`Workspace` 新增 `byImportPath map`，分组 identity
  改为「ImportPath 优先、否则 package 声明名」。两个同名包带不同 ImportPath 即分成
  两个独立 group，各持自己的 pubDecls/类型索引。
- `wsGroup` 加 `identity` 与反向指针 `w`；`pubDecl` 加 `identity`。新增
  `groupForImportPath(path)`：先完整路径精确匹配，未登记回退末段（兼容旧调用/std）。
- 全链路改用 identity：`crossResolve` / `dotResolveAt`（selector/点导入定义）、
  `selectorRefsTo` / `dotImportRefsTo`（references/rename 目标判定）、
  `resolveTypeRefDepth`（类型引用的跨包解析）、`Completion` / `SignatureAt`
  （补全/签名切包）、`interfaceAt` 本包回退。
- **兼容**：未传 ImportPath 的调用仍按 package 声明名分组，行为不变（守门测试覆盖）。

**LSP 接线**：`gxWorkspace()` 构造 WSDoc 时用 `importPathOf(uri)`——从文件目录向上找
go.mod，命中则 `modulePath + 相对目录`，散文件返回空串回退。

**PSI 接线**：`OpenDocument` 加可选 `importPath ...string`（可变参数兼容全部既有调用），
存到 `docState`，`workspace()` 传给 WSDoc；gxserver `command` 加 `importPath` 字段，
`OPEN_DOCUMENT` 透传。IDE 可选提供，未提供回退旧行为。

**验证**：gxcore 4 个（两 util 分两组、au/bu.Help 精确定义、references 不串包、无
ImportPath 兼容合并）；桌面 LSP 1 个（真实 go.mod 项目两 util）；PSI 1 个。全量
gox-core 37 包、framework 26 包绿。

**依赖升级**：framework pseudo-version `43c530c0c58d` → `00394376e2ef`。

**提交**：gox-core `0039437`；framework 本提交。

**§10.18b 类型图链路 identity 补齐（同批收尾）**：上轮 §10.18 只统一了 selector /
点导入 / 补全 / 签名切包，`buildTypeIndex` 里 `typeKey.pkg` / `methodKey.recv.pkg`
仍用 package 声明名，而 `w.types` / `w.groups` 以 identity 为 key——传 ImportPath
后二者不一致。3 个隐藏 bug：
1. `resolveMethodCall` 用 `key.pkg(identity) != g.pkg(声明名)` 判跨包，恒真，本包
   私有方法被误当跨包私有而过滤（Definition/Hover 丢失）。
2. `interfaceAt` 用 `w.types[mi.recv.pkg]`（声明名）查接口，传 ImportPath 后查不到，
   Implementation 从接口方法名发起时实现集为空。
3. `methodInfoAt` 遍历全部 group 用 anchor 偏移匹配方法声明，而各 group 拼接源码
   都从 0 计偏移，同名包相同源码的 anchor 碰撞——从 a/util 声明查引用会串到 b/util。

修复：三处 key 构造改用 `g.identity`；可见性判断改 `key.pkg != g.identity`；
`methodInfoAt` 限定光标所属 group 的 `w.types[g.identity]`；Hover 类型文本用
`pkgFromImportPath(mi.recv.pkg)` 取包名末段显示（避免完整路径）。

**验证**：gxcore 新增 9 个守门测试（`samepkg_typelink_test.go`：本包私有方法可见、
同名包 method/type definition 不串、声明侧 method references 不串、传路径 Implementation、
typeKey identity 白盒、completion 不串、implementation 跨包定位不串、Hover 短包名），
全量零回归。

**依赖升级**：framework pseudo-version `00394376e2ef` → `d6d29c430b60`。

**提交**：gox-core `d6d29c4`；framework 本提交。

### §10.19 链式 receiver 补全（Completion 复用类型图）

**背景**：`Completion` 的形态B 原用 `resolveReceiver` 只解析点号左侧紧邻的单个
标识符，字段链 `b.inner.` 与调用链 `makeThing().` 的接收者类型无法解析 → 补全为空。
而 `receiverTypeKeyAt`（Definition/Hover 同源）已支持三种形态（简单变量、字段链、
调用链）。本轮让 Completion 复用它，补齐编辑器补全的最后一种形态。

**实现（`editorapi.go`）**：
- 形态B 改为先调 `receiverTypeKeyAt(g, dot, seen)` 解析链式接收者；失败再回退
  `resolveReceiver`（保留「类型名直接解析」能力，如 `Thing.`）。
- 点号左侧标识符提取不再作为提前返回条件：`makeThing().` 左侧是 `)` 而非标识符，
  原先 `s >= e → return nil` 会挡在形态B 之前；现 recv 可为空，形态A（包别名）
  仅在拿到标识符时判断，形态B 链式解析不依赖 recv。
- 回退 `resolveReceiver` 仅在 `recv != ""` 时执行，避免空标识符 + 负偏移。

**验证**：gxcore 新增 3 个守门测试（`chaincompletion_test.go`：字段链、调用链、
带前缀 `b.inner.D`），连同既有 5 个 completion 测试共 8 个全过，全量零回归。

**依赖升级**：framework pseudo-version `d6d29c430b60` → `8864f6acf046`。

**提交**：gox-core `8864f6a`；framework 无需改代码（API 签名未变），仅升级依赖。

### §10.20 结构化 implements（按签名精确匹配）

**背景**：`Implementations` 原用「接口方法名集合 ⊆ 候选类型方法名集合」判定，
同名但签名不同的方法（如接口 `work(int)` vs 类型 `work()`）被误判为实现。
本轮升级为结构化签名匹配。

**实现**：
- `methodInfo` 新增 `sig` 字段。`methodSignature(src, start, end, name)` 从方法声明
  token 流提取规范化签名 `(类型,类型)->结果`：定位方法名后的参数括号（跳过 receiver
  括号），按顶层逗号分段，去掉参数名只留类型，返回类型取 `)` 后到 `{` 前的类型 token。
  接口方法与具名方法共用同一逻辑，故可直接比较。
- `paramTypesFromSegs` 处理 Go/GX 共享类型 `x, y int`（x 继承 y 的 int），
  `isPlainParamName` 区分内置类型名与待共享的参数名；支持 `pkg.Type`、`*T`、`[]T`、
  自定义类型。
- `methodsSatisfy`：接口每个方法在候选类型上须同名存在，且双方 sig 都非空时须相等；
  任一方 sig 为空退化到名字匹配（兼容特殊语法，零回归）。

**验证**：gxcore 新增 `implsig_test.go`（签名不同不误判、参数名不同但类型相同能匹配、
共享类型写法、签名提取白盒含 `[]int`/`*T`/`pkg.Type`/自定义类型），连同既有
implementations 测试全过，全量零回归。

**依赖升级**：framework pseudo-version `8864f6acf046` → `b540892b1fc8`。

**提交**：gox-core `b540892`；framework 无需改代码，仅升级依赖。

**后续**：`map[K]V` / `chan T` / 泛型类型文本已于 §10.21 补齐。签名匹配仍按文本
规范化（未做别名展开与类型等价归一）。

### §10.21 复杂类型文本：map / chan / 泛型实例

**背景**：类型文本链路只识别 `T` / `*T` / `[]T` / `f.T`，对 `map[K]V`、`chan T`、
`<-chan T` / `chan<- T`、泛型实例 `Box[int]` 全面失灵。复现确认四类缺口：
- `resolveTypeRefDepth` 对复杂类型文本一律返回 nil → 泛型实例变量 `b f.Box[int]`
  的 `b.Get()` 跳转、`b.` 补全全部失效；
- 泛型声明 `type Box[T any] struct` 被判为 alias、字段/方法全丢（`parseType` 未跳过
  类型参数列表），且 receiver `b Box[T]` 被取「最后 Ident」错认成泛型参数 T；
- 签名提取把 `chan int` 拼成 `chanint`；
- 类型标注引用边只取「最后 Ident」，`map[K]V` 只有 V 有节点、泛型 `Box[int]`
  只有 int 有节点（构造子 Box 无节点）。

**实现**：
- `coreTypeText(typeText)` 归一复杂类型到可查表的构造子名（`*T`/`[]T`/`[N]T`/`chan T`/
  `<-chan T`/`chan<- T`→T；`map[K]V`→V；`Box[int]`/`f.Box[int]`→构造子），递归处理嵌套
  并在 `resolveTypeRefDepth` 入口复用；`matchingBracket` 做嵌套方括号配对。
- `parseType` 在类型名后跳过类型参数列表 `[..]`（`matchParen`），使泛型 struct/interface
  照常建 NTypeSpec/字段/方法；`receiverTypeName` 改为跳过 `(` 与变量名后取类型表达式
  交 `coreTypeText`（Box[T]→Box），不再错取泛型参数 T。
- `typeTokensText` 规范化签名文本：标识符相邻补空格（`chan int`）、`<-chan` 紧凑、
  `map[K]V`/`*T`/`Box[int]` 保持紧凑；参数段与返回类型共用。`parseTypeAnnotationRefs`
  改为对每个有效类型标识符建 NIdentExpr（跳过 map/chan 关键字与后跟 `.` 的包别名），
  覆盖 map 的 K/V、chan 元素类型、泛型构造子与实参。

**验证**：gxcore 新增 `complextype_test.go`（复杂类型解析白盒、泛型实例方法跳转/补全、
构造子 goto-def、签名提取、map K/V 与构造子引用边），连同既有签名/implements 测试全过，
全量 32 包零回归。

**依赖升级**：framework pseudo-version `b540892b1fc8` → `f68ce635796a`。

**提交**：gox-core `f68ce63`；framework 无需改代码（API 签名未变），仅升级依赖。

### §10.22 签名别名展开与类型等价归一

**背景**：§10.20 的 implements 签名匹配按文本规范化，`type Alias = int` 与 `int`
被视为不同签名——接口 `work(int)` 与实现 `work(Alias)` 漏判为实现。复现确认四类：
同包纯别名、别名链（A=B=int）、复合类型内别名（`map[K]Alias`/`chan Alias`/`*Alias`）、
跨包别名（`f.Alias` 定义在被导入包）。

**实现**：
- `methodsSatisfy` 从纯函数改为 Workspace 方法，比较前对双方签名各按方法声明
  所在 group 做别名归一。
- `canonicalSig(sig, pkgID)` → `canonicalFragment` token 化签名，逐个展开具名类型；
  `expandNamedType(qual, name, ctx, seen)` 沿 `typeDeclInfo.aliasTo` 链展开到终点，
  限定名 `f.Alias` 先用 ctx 的 import 绑定解析到目标 group 再查别名；别名目标文本
  在别名声明所在 group 上下文递归展开。结构符/空格/内置类型原样保留；非别名保留
  限定前缀（避免不同包同名类型误等价）。
- 访问集合 `seen` 防环：`type A = B; type B = A` 在某节点命中即停，保证不死循环、
  比较稳定。

**验证**：gxcore 新增 `aliassig_test.go`（同包别名、别名链、map/chan/* 复合别名、
跨包别名、别名环不 panic、非别名不误等价的反向断言），连同既有签名/implements
测试全过，全量 32 包零回归。

**依赖升级**：framework pseudo-version `f68ce635796a` → `4e62459cb409`。

**提交**：gox-core 本提交；framework 无需改代码（API 签名未变），仅升级依赖。

**后续**：go/types 完整类型身份已在本章 §10.23 引入（类型权威层），弥补本节
文本归一无法覆盖的泛型实例化等语义。

### §10.23 go/types 类型权威层（复用 Go 原生类型系统）

**背景**：GX = Go 语法 + 语法糖，降级产物是等价标准 Go。既然 Go 类型系统本就是
GX 的类型系统，§10.20–§10.22 手写文本归一是绕路——`type A = B` 与 B 的完全等价、
泛型实例化 `Box[int]` 的方法集按实参替换，文本归一都不可靠。用户提出「不能引入
Go 原始类型吗，我们毕竟只是修改了 Go 语法」，遂引入 go/types 权威层。

**实证先行**（临时 spike，未入生产）：
- GX 降级后 `pub work(x int)` → `Work(x int)`，`type Alias = int` 原样保留，
  `types.Implements(Impl, Worker)=true`、`(Wrong, Worker)=false`；
- GX 类型锚点经 `sourcemap.GxToGo` 可精确映回 Go 声明名；
- 拼接源码含多个 package clause → 降级非法，必须按单文档分别降级、同包多文件 Check；
- 递归 importer（GX 包现场降级 + std 回退 importer.Default）跨包别名判定正确。

**实现**（`pkg/gxcore/typeauthority.go`）：
- `typeAuthority` 懒加载、并发安全、按 identity 缓存 `go/types.Package`；每个 GX
  文档经 `compiler.Compile` 降级为 GoSource，作为同包多文件交给 `types.Config.Check`；
- `gxImporter` 递归：GX 包从 workspace 源码现场降级 Check，标准库/三方包回退
  `importer.Default`；GX 注入的运行时包缺失由 `Error` 回调容忍，不影响类型声明入 scope；
- `AuthorityImplements(iface, cand) (ok, decided)`：`types.Implements` 精确判定，
  同时检查 T 与 *T 覆盖指针接收者方法集；`decided=false` 表示权威层不可用/失败；
- `Implementations` 改为权威层优先、`decided=false` 回退 §10.20–§10.22 轻量签名匹配，
  零行为回归（std/GOROOT/异常源码仍走原路径）。

**关键收益**：泛型实例化——`IntBox = Box[int]` 的 `get() int` 满足 `Getter` 接口、
`StrBox = Box[string]` 不满足，权威层正确判定；这是手写文本签名无法做到的。
白盒确认权威层真正生效（轻量图把 `type Impl int` 误判为 alias，权威层仍正确判 implements）。

**验证**：gxcore 新增 `typeauthority_test.go`（权威层生效性白盒、非实现拒绝、泛型实例化、
端到端 implements、跨包递归 importer、失败回退），连同既有 implements/同名包测试全过，
全量 32 包零回归。

**依赖升级**：framework pseudo-version `4e62459cb409` → `0b4d43999278`。

**提交**：gox-core `0b4d439`；framework 无需改代码（API 签名未变），仅升级依赖。

**剩余缺口**：无已知语义缺口。类型身份以 go/types 为准（权威层可用时），轻量图作回退。
