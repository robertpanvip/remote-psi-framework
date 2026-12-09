# Simple Language Go 侧语义层：跳转 / 引用 / 高亮

> 研究分支 `research/pk-builder-native-ast`。本文记录第一门「结构 + 语义」完整的
> Go 移植语言：**Simple Language**（languageId=3）。前四门移植（tsgo/simplelang/toml/json）
> 只做结构层；本文在其上补齐语义层，使 Go 侧能独立回答跳转、引用、高亮、重命名。

## 1. 为什么选 Simple Language

用户诉求：「移植一门可以跳转、有引用关系、有高亮的」。三件套的本质是**引用解析
（resolve）**——定义点、引用点、两者的精确边。候选语言必须有**官方真实语义可对照**，
不做臆造：

| 候选 | 引用语义 ground truth | 结论 |
|---|---|---|
| Simple Language | `SemanticEcosystemTest` 6 个测试覆盖 resolve/goto/findUsages/rename/annotator/folding；`SemanticUtil.resolveValue` 规则明确 | ✅ 选它 |
| TOML | `TomlSemanticEcosystemTest` 只有 brace/folding/structure，无引用 | ❌ |
| JSON | 官方无 PSI 引用（`$ref` 属 schema 层，不臆造） | ❌ |
| tsgo | 语义在 inproc 测试引擎，非 byId 符号表路线 | ❌（另轨） |

## 2. 语义规则（与 Kotlin 侧逐字一致）

来源：`intellij-adapter/.../semantic/SemanticUtil.java` + `SemanticEcosystemTest.java`。

> VALUE 叶子引用**同文件中同名 KEY 的 PROPERTY 声明**。

- **定义**：`PROPERTY` 复合节点的子 `KEY`（名称 = KEY 文本）
- **引用**：`VALUE` 叶子（名称 = VALUE 文本）
- **绑定**：Build 期一次性把每个 VALUE 连到**第一个**同名 PROPERTY（前序顺序，与
  `PsiTreeUtil.findChildrenOfType` 一致），生成 `ref→def` / `def→refs` 精确边；未解析
  （如 `qux`）不建边，等价于 Kotlin `resolve()==null`。
- **关键**：绑定虽按名字，但**只在 Build 期做一次**并物化为边；运行时 Resolve/FindUsages
  只查边，不做按名字的全局扫描——与 toy 语言「词法作用域精确边」同原则，符合
  docs/17「不能按名字运行时匹配」的约束。

## 3. 实现（`runtime-go/simplelang/semantic.go`）

- `BuildSymbols(src, snapshotID, documentVersion) (*semantic.Table, error)`
- **nodeId 同源**：复用 `ParseTree.ToLogicalNodes()` 的结构路径稳定 ID（前序遍历），
  与 Snapshot 的 `NodeRecord.NodeID` 一致——否则 byId 查不到。实现里逐节点校验
  `typeIDOf(flat[i].Type) == ln[i].TypeID` 防止两处遍历顺序漂移。
- 返回标准 `*semantic.Table`，直接复用 `Resolve`/`FindUsages`/`Rename`/`SemanticTokens`
  全部查询逻辑；无需为新语言复制语义实现。

为支持外部语言注入符号，`semantic/symbol.go` 新增公开构造入口：

```go
func NewTable(snapshotID, documentVersion uint64, symbols []Symbol,
    refToDef map[uint64]uint64, defToRefs map[uint64][]uint64) *Table
```

toy 的 `Build` 路径未改（零回归）。

## 4. 三件套如何被消费

| 能力 | 入口 | 链路 |
|---|---|---|
| **跳转** | `ByIdClient.CallResolve(refId)` | 绑定符号表后本地短路 → `Table.Resolve` → 定义 nodeId；未解析返回 `ByIdNull` |
| **引用** | `ByIdClient.CallGetReferences(defId)` | 本地短路 → `Table.FindUsages` → 引用 nodeId[] |
| **高亮** | `SemanticRpcClient.semanticTokens` | `semanticserver` 从 `Table.SemanticTokens()` 取区间+角色；role 2=定义(参数色)、3=引用(局部变量色)，对齐 `RemoteSemanticHighlightAnnotator` |
| 重命名 | `Table.Rename` | 定义 KEY + 所有 VALUE 生成 TextEdit（UTF-16 区间） |

生产跨进程路径（`semanticserver`/`cmd/*`）本轮**未新增语义代码**——Go 侧符号表是
权威数据源，既可被本地短路消费，也可被既有 semanticTokens RPC 消费。IDE 侧 simplelang
的跳转/引用原本就由 `PsiReferenceContributor` 在原生 PSI 上工作（`SemanticEcosystemTest`
已验证），本轮不改变该路径。

## 5. 验证（与 Kotlin ground truth 对拍）

源码用 Kotlin 侧同一份 `foo=bar / bar=foo / baz=qux`，逐项复刻 `SemanticEcosystemTest` 断言。

**`runtime-go/simplelang/semantic_test.go`**（6 测试全过）：

| 测试 | 对应 Kotlin 断言 | 结果 |
|---|---|---|
| `TestSemanticResolve` | bar→PROPERTY bar、foo→foo、qux→null | ✅ |
| `TestSemanticFindUsages` | findUsages(bar)=1 | ✅（qux 不出现在任何 def 的引用列表） |
| `TestSemanticTokens` | 语义高亮区间 | ✅ 3 定义 + 3 引用，区间非空、角色 2/3 |
| `TestSemanticRename` | rename foo→alpha 影响 1 处 VALUE | ✅ 2 edits（1 KEY + 1 VALUE） |
| `TestSymbolsBindToLocalTree` | nodeId 与 Snapshot 同源 | ✅ 所有符号 nodeId 在对象树中可命中；`view.Node(ref).ReferenceID()` 命中定义 |
| `TestEcoSourceShape` | fixture 形状守卫 | ✅ |

**`runtime-go/semantic/simplelang_semantic_bridge_test.go`**（真实 ByIdClient 入口）：

- 不启 server，`client.BindLocalTree(view)` 后 `CallResolve(VALUE bar)` 命中 PROPERTY bar、
  `CallGetReferences(PROPERTY bar)` 返回 `[VALUE bar]`——若误走跨进程会因无响应超时，
  以此证明**跳转/引用零 IPC**；未解析 qux 返回 `ByIdNull`。

前向引用也正确（`foo=bar` 第一行的 VALUE `bar` 解析到第二行 PROPERTY `bar`）。

## 6. 范围与边界

- 语义规则是 Simple Language 官方教程语义（`SemanticUtil` 已固化），不是臆造。
- 精确边 Build 期物化，运行时零按名匹配；世代内不可变，换代随 Snapshot 整体替换。
- 未解析引用（qux）无精确边——诊断（annotator）由 IDE 侧原生 PSI 承担，Go 侧只提供
  「无边」这一事实。
- 语义仍在**单文档**范围（与 Kotlin `resolveValue` 的 `getContainingFile` 一致）；跨文档
  语义属 toy 的 `ProjectIndex` 路线，simplelang 不涉及。
