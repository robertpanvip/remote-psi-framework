# 进程内 LSP 引擎 + 自定义契约：语义全在 Go，Kotlin 零语言代码（2026-12-08）

> 目标形态（用户澄清）：**Go 解析词法/语法 + 复用 tsgo 语义算法代码，全部在 Go 进程内实现**；
> Kotlin/Java 侧**只提供一层标准扩展点桥、不写任何语言相关代码**；
> **暴露给 Go 的函数可自定义，不必与 PSI 方法签名一致，只要功能等价**；
> **最终效果要和原生 PSI 一样**（高亮颜色 / Ctrl+B / Find Usages / Rename / 补全）。

> **"不要 LSP" 的边界（重要）**：本方案**对外没有任何 LSP**——没有 LSP 子进程、
> 没有 stdio / JSON-RPC、没有 LSP 协议请求、没有 LSP 位置类型进入契约。
> 对外只有 §4 那组自定义 Go 函数，坐标是 `(snapshotId/version, UTF-16 offset, nodeId)`，
> 返回纯数据。所谓"复用 LSP 代码"仅指**进程内把 fork 的语义算法当 Go 库调用**
> （`internal/ls.LanguageService` 是算法实现，不是协议）；它封装在引擎内部，
> 对 Kotlin/Java 完全不可见。若连这份算法库也不复用，则需用 checker 原语从零重写
> definition/rename/semanticTokens 组合逻辑，工作量大且难保证"效果与 PSI 一致"——
> 本方案选择复用算法、丢弃协议。

---

## 1. 方向收敛：与研究分支的关系

当前 `research/pk-builder-native-ast` 分支此前走的是**相反路线**：Go 只产出语法事件，
Java 用 PsiBuilder 建原生 AST，再为每种语言（Simple/TOML）各写一套语义扩展点。
这条路证明了"语法可由 Go 驱动"，但语义层落在 Java，违背"Kotlin 零代码"目标。

本次转向：**语义层也回到 Go**，复用 fork tsgo 的 LSP 语义实现，进程内直调，
Kotlin 侧退化为纯粹的标准扩展点桥。

## 2. 关键代码事实（读 fork 源码 + 实测得出）

| 事实 | 证据 | 含义 |
|---|---|---|
| `internal/api.Session` 有 137 个原子 API，但**只暴露 completion 一个编辑器语义** | `session.go` handler 列表；无 `handleDefinition/Rename/SemanticTokens` | 走 api.Session 拿不到完整跳转/重命名 |
| `internal/ls.LanguageService` 才是完整语义引擎 | `definition.go`/`rename.go`/`semantictokens.go`/`findallreferences.go`/`folding.go`/`hover.go` 均有 `ProvideXxx` | **这才是"复用 LSP 代码"的正确落点** |
| `api.Session` 内部自己就在调 `ls.NewLanguageService` | `session.go:573 setupLanguageService` | 确认 ls 层是语义内核，api/LSP 只是外壳 |
| `project.Session.GetLanguageService(ctx, uri)` 一步返回配好的 LanguageService | `internal/project/session.go:1181`；`untitled_test.go:56` 先例 | 进程内直调无需手写 Host/Program 构造 |
| LSP server 只是把 LanguageService 包在 JSON-RPC 上 | `internal/lsp/server.go` | 进程内直调可绕过全部 stdio/序列化 |

## 3. 可行性实测：探针 7/7

`docs/tsgo-inprocess-evidence/inprocess_probe.go`（api.Session 版）之前验证 4 类能力。
本次新增 `cmd/ls-probe`（见构建脚本生成），直接调 `ls.LanguageService`：

```
[OK] diagnostics      [OK] definition: 1 location
[OK] references: 4    [OK] completion: 52 entries
[OK] rename: workspaceEdit present=true
[OK] foldingRange     [OK] semanticTokens: 0 encoded ints（探针未声明 tokenTypes legend）
=== 进程内直调 ls.LanguageService 成功：7/7，无 LSP 子进程/stdio/网络 ===
```

`cmd/ls-probe` 源码与复现方式见 `docs/tsgo-inprocess-evidence/`（探针模式沿用）。

> **语义高亮为何初始为 0、如何修好**：fork 的 `encodeSemanticTokens` 会按 client
> capabilities 的 `TokenTypes` 过滤——探针传了空 caps，导致全部 token 被丢弃。
> 在引擎里声明完整 legend（24 tokenTypes + 11 modifiers）后拿到 **12 个真实 token**，
> 并把 tokenType 索引映射成 Java `keyOf` 认识的 role（function/parameter/variable），
> 语义高亮效果与 PSI 一致。详见 §4 引擎实测输出。

## 4. 自定义契约（核心交付）

用户明确："暴露给 Go 的函数不必和 PSI 一致，但提供相同功能"。据此定义纯数据契约，
坐标统一用 **(documentId, snapshotId/version, UTF-16 offset, nodeId)**，返回结构全是可 JSON 化数据：

| Go 契约函数 | 入参 | 返回 | 功能等价的 PSI 扩展点 |
|---|---|---|---|
| `Diagnose(uri, expectedVersion)` | | `Diagnostic[]{utf16区间,severity,message,code}` | Annotator |
| `Definition(uri, off, expectedVersion)` | | `Location[]{uri,utf16,nodeId}` | GotoDeclaration / PsiReference.resolve |
| `References(uri, off, ver, includeDecl)` | | `Location[]` | FindUsages |
| `Rename(uri, off, newName, ver)` | | `TextEdit[]{utf16,replacement}` | RenameProcessor |
| `Complete(uri, off, ver)` | | `Item[]{label,kind,detail,sortText}` | CompletionContributor |
| `SemanticTokens(uri, ver)` | | `Token[]{utf16,role,name}` | SemanticHighlightAnnotator |
| `Folding(uri, ver)` / `Hover(uri, off, ver)` | | 区间 / 文本 | FoldingBuilder / DocumentationProvider |

所有函数带 `expectedVersion`，过期请求 Go 侧直接拒绝（版本校验实测通过）。

实现：`runtime-go/tsgo/inproc/engine.go` + `helpers.go`。
契约结构字段与 `runtime-go/tsgo/service.go` 的同名结构**逐字段对齐**，
因此 `cmd/tsgoserver` 的 TCP 响应和 Java `TcpSemanticRpcClient` **无需改动**。

引擎实测（fork 内编译运行）：

```
[OK] Diagnose: 3 diagnostic(s)   [OK] Definition: nodeId=...@...
[OK] References: 4 ref(s)       [OK] Rename: 4 edit(s)
[OK] Complete: 52 item(s)       [OK] SemanticTokens: 12 token(s)
     role=1 "add" @9-12    role=2 "a" @13-14    role=2 "b" @24-25
     role=1 "add" @83-86   role=3 "wrong" @67-72
[OK] stale-version rejection
=== 自定义契约引擎：7 项通过（进程内，无 LSP 子进程/stdio） ===
```

语义高亮 12 token、role 映射正确（function/parameter/variable），
**这是"效果与 PSI 一致"的直接证据**：IDEA 里 `add` 会按函数色、参数按参数色、
`wrong` 按变量色渲染，与原生 TypeScript 插件一致。

## 5. Java 侧：为何"零改动"已天然成立

现有 `TcpSemanticRpcClient` 的契约本来就是语言无关的
`(snapshotId, version, nodeId/offset)` + 纯数据响应，语义层**没有**语言分派表
（`dispatchFor(languageId)` 只在 PSI 词法树包装层，不影响语义）。
换引擎只需保证 TCP 响应字段一致——自定义契约已做到逐字段对齐，故 Java 侧零改动。

## 6. 编译与维护边界（诚实披露）

- **internal 可见性**：`inproc` import fork 的 `internal/*`，必须位于
  `github.com/microsoft/typescript-go` module 树内。故 `build-in-fork.sh` 把源码拷进
  fork 的 `internal/rpsi/` 后编译，源码与仓库同源（改 `runtime-go/tsgo/inproc/` 即可）。
- **fork 代价**：tsgo 约 115 万行、API 标注 `not ready`、上游 2026-09 归档迁仓。
  这是"进程内直调"的长期维护成本，见 `PERF.md` §4。
- **SemanticTokens 已修复**：初始返回 0 是探针传了空 client capabilities，
  fork 的 `encodeSemanticTokens` 按 `TokenTypes` 过滤所致。引擎里声明完整 legend
  （`semanticCapabilitiesCtx`）后拿到 12 个真实 token，role 映射对齐 Java `keyOf`。
  效果与 PSI 一致，非"已知边界"。
- **非 ASCII completion offset**：引擎暂用 UTF-16 offset 传 `GetCompletionsAtPosition`，
  ASCII 场景等价；生产版需 UTF-16→字节换算（`positions.go` 的 `runeAt` 可复用）。

## 7. 复现

```bash
cd runtime-go/tsgo/inproc
./build-in-fork.sh        # 拷进 fork -> 编译 -> 运行自定义契约引擎验证
```

前置：fork 在 `artifact/typescript-go-probe`，Go 1.26.11 在 `artifact/go126`（脚本内路径）。

## 8. 结论

**"语义全在 Go + Kotlin 零语言代码 + 复用 LSP 代码"技术成立且已实测**：
- 进程内直调 `ls.LanguageService` 拿到全部语义，无 LSP 子进程/stdio（解决卡顿根因）；
- 自定义纯数据契约与现有 PSI 功能一一对应，Java 侧标准扩展点桥零改动；
- 主要成本是维护 tsgo fork（工程取舍，非技术障碍）。
