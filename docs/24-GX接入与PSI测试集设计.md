# 24. GX 接入 framework 与 PSI 测试集设计（2026-12-09）

## 0. 诉求与决策链

用户诉求（原话链）：

> 把 robertpanvip/idea-plugin.git 接入我们这个呢，这个库之前实现我感觉实现的很有问题。
> 我觉得你可以参考 idea 实现的 go 语言 psi 集成的测试集，来设计我们 gx 这门语言的测试集。
>
> （补充）gox-lsp 实现不标准，我想找参照物。

经三轮澄清，拍板的方向：

1. **仓库**：确认是组织仓库 `gox-projects/idea-plugin`（`robertpanvip/idea-plugin` 是 404）。
   GX 语言本体在 `robertpanvip/gox-core`（`.gx` 后缀，编译到 Go 的薄语法层，273 个 `_test.go`）。
2. **接入方式**：gox-core（Go）写核心，idea-plugin 中接入我们这个 framework（跨进程 byId + 真实 PSI）。
3. **测试集**：以 **JetBrains 官方 Go 插件的 PSI 集成测试集**为范本，落在 **IDEA 平台测试层**，给 idea-plugin 补真 PSI 树测试。
4. **gox-lsp**：不标准，找参照物（标准 LSP 实现 + 标准库），一并整改。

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

### 1.4 三仓关系图

```
gox-core(Go)  ──编译/LSP/语义──▶  gox-lsp 进程
     │ Go 侧语言服务(Snapshot 产出)                │ stdio LSP
     ▼                                              ▼
remote-psi-framework ──byId/Snapshot/真实PSI──▶ idea-plugin(Kotlin)
   (Go runtime + Kotlin 适配)                       (.gx 文件类型/高亮/PSI)
```

---

## 2. 接入方案：idea-plugin 接 framework

### 2.1 目标形态

- **gox-core** 负责：GX 词法 + 语法结构解析 + 语义（跳转/引用/高亮），产出 framework 的 Snapshot（结构层，仿 simplelang/toml/json 范式），`languageId=6`。
- **idea-plugin** 负责：`.gx` 文件类型、语法高亮、PSI 树承载、IDE 集成；用 framework 的 `RemotePsiBridge.bind(file, reader, rpc)` 替换现在的假 PSI + 独立 LSP 直连。
- **framework** 负责：跨进程 byId 通道、Snapshot 换代、真实 PSI 树（轨 B）、语义 RPC 预取缓存（已接 hover）。

### 2.2 落地步骤（每步可独立验证/回滚）

| 批次 | 内容 | 验证 |
|---|---|---|
| P0 | gox-core 增 `runtime-go/gx`（词法/结构解析）+ `gx/snapshot.go`，产出稳定 nodeId（FNV-1a 结构路径）+ UTF-16 区间 + typeId 映射，languageId=6 | Go 单测 + Snapshot SHA256 字节守卫 + 本地对象树零 IPC |
| P1 | gox-core 语义层 `BuildSymbols()` 物化精确边（resolve/refs），仿 simplelang | 对拍 gox-lsp 的 definition/references 输出 |
| P2 | idea-plugin 依赖 framework，`.gx` 走 `RemoteFileViewProviderFactory` + `autoBind` 注入真实 rpc | 平台测试：`.gx` 文件能建树、结构 op 本地短路 |
| P3 | idea-plugin 移除 `GoxParserDefinition` 的假 PSI 与两套按名扫描，改由 framework 轨 B 建真树 | ParsingTestCase（见 §3）全绿 |
| P4 | gox-lsp 标准化（见 §4），idea-plugin 的语义数据源从"直连 LSP"切到 framework 语义 RPC | 端到端 hover/跳转/引用 against gox-lsp |

> **关键取舍**：P2–P3 会动 idea-plugin 的核心 PSI 层，属于重写级改动。建议先在 framework 里把 P0/P1 做扎实（独立、可验证），再决定 idea-plugin 侧的切换节奏。本文先完成设计，实现另行分批。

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

### 3.4 ground truth（关键——不能用不标准的 gox-lsp 当唯一基准）

分两层，避免"错题集"：

1. **结构层（解析树）**：ground truth = **我们 framework 轨 B 产出的原生 PSI 树**（`gox-core` 结构解析 → Snapshot → `NativeAstBuilder`），这是可复现的自洽基准；用 `.txt` 固化，任何 parser 改动都要更新 `.txt`（与 Go 插件同款）。
2. **语义层（resolve/refs/hover）**：ground truth = **gox-core 编译期符号/类型信息**（`gxcomplete`/`internal/typecheck`），而非 gox-lsp 的符号表近似；gox-lsp 的输出作为**对照项**（§4 整改后逐步对齐）。这样即使 gox-lsp 不标准，测试集仍有可信基准。

---

## 4. gox-lsp 标准化：不标准点 + 参照物

### 4.1 已定位的不标准点（源码实证）

| # | 偏差 | 证据 | 影响 |
|---|---|---|---|
| 1 | 手写 JSON-RPC 类型 + 手写 `switch req.Method` 分发 | `internal/lsp/protocol.go`、`server.go:227-262` | 类型定义是"够用子集"（`InitializeParams.Capabilities struct{}` 空结构，忽略客户端能力）；新 method 要手写 |
| 2 | didChange 只取最后一个 `ContentChange.text` | `server.go:283-291`，声明 `textDocumentSync:1`(full) | full 同步下勉强合法，但 range 增量场景丢更新；不读 `rangeLength`/多 change |
| 3 | 位置编码靠 JSON round-trip 递归改写 | `position_encoding.go` `convertValueCharsToUtf16` marshal→unmarshal→walk | 每个响应两轮 JSON + 全树遍历，脆弱且慢；UTF-16↔字节列转换函数自研 |
| 4 | 语义基于符号表而非类型图 | `pkg/goxlsp/symbolmap.go`、`session.go` 注释"基于源码符号表" | 跨文件/类型推断能力弱；与 `gxcomplete` 的真实类型图两套实现 |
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

1. **先统一语义源**：`pkg/goxlsp` 与 `internal/lsp` 都走 `internal/typecheck`，消除符号表近似——收益最大（测试集 ground truth 也随之稳固）。
2. **换标准协议库**：用 `x/tools/internal/lsp/protocol` 或 `sourcegraph/go-lsp` 替换手写类型，`InitializeParams` 支持客户端能力。
3. **位置编码协商**：initialize 定 `positionEncoding`，去掉响应侧 JSON round-trip。
4. **增量同步**：didChange 应用 range 增量。
5. **诊断收敛**：pull/push 二选一，去掉双轨。

---

## 5. 范围与边界（诚实）

- 本文是**设计**，本轮**不改任何仓库代码**。实现按 §2.2 批次推进，每批独立验证。
- idea-plugin 仓库不在本地工作区（GitHub 组织仓，且当前环境 clone/tarball 被 502 挡住，靠 GitHub API 逐文件读取源码）——P2 起需要先把 idea-plugin 拉到可写工作副本。
- GX 语言规范仍 v0、语法可能调整，`.txt` 期望树需随规范版本同步维护（与 Go 插件同款成本）。
- 测试集 ground truth 采用"结构层自洽 + 语义层类型图"双层，不依赖不标准的 gox-lsp；gox-lsp 整改是并行路线，不阻塞测试集设计。
- 三个仓库（gox-core / remote-psi-framework / idea-plugin）需相邻放置、跨仓引用，工程协调成本较高。

## 6. 待用户确认的开放项

1. 实现顺序：先 P0/P1（framework 侧 Go 核心，独立可验证）还是先搭 idea-plugin 测试骨架？
2. idea-plugin 的工作副本放哪（新 clone 到 `/workspace` 还是指定路径）？
3. gox-lsp 整改是否纳入本轮，还是测试集设计定稿后单独立项？
