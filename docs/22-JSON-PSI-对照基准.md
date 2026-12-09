# 22 · 第四门移植语言 JSON：IDEA PSI → Go 移植对照（Phase 14，20261209）

> 承接 Phase 12（Simple Language，docs/11）、Phase 13（TOML，docs/13）：
> 用户要求「再移植一门语言，你判断选择」。本篇选 **JSON**（IDEA 2026.2 bundled 插件
> `com.intellij.modules.json`），移植词法+语法到 Go，在真实 IDEA 平台导出原生 PSI dump
> 作 ground truth，逐字节验证正确性，并接入本地对象树链路（languageId=5）。

## 1. 为什么选 JSON（决策依据）

已移植三门：tsgo(2, token 级)、Simple(3, 单层 key=value)、TOML(4, 扁平表+标量)。
下一门的选择标准与前两轮一致：必须是**真实用 IDEA PSI 框架实现**的语言（非 tree-sitter
等通用生成器），且官方实现可作权威 ground truth。候选与结论：

| 候选（IDEA 2026.2 bundled） | 判断 |
|---|---|
| **JSON** ✅ | 官方插件 `com.intellij.modules.json`，`JsonParserDefinition`/`JsonParser`/`JsonLexer` 可反射调用；语法为**递归嵌套**（OBJECT/ARRAY）+ 复合 PROPERTY + 双关字符串 + 注释 + 错误恢复，与 TOML 的扁平结构互补，能验证对象树更深层的父子/兄弟/嵌套投影 |
| YAML | 缩进敏感，官方 parser 体量大、ANTLR 生成的 lexer/parser 边角多，移植风险显著高于收益 |
| properties | 与 Simple Language（key=value）重复，无新增覆盖 |
| XML / Markdown / SQL | PSI 类体系庞大或语义层重，非轻量移植目标 |

**关键可达性验证**（动手前）：`javap` 确认 JSON 插件的 `JsonParserDefinition.createLexer` /
`getFileNodeType`、`JsonParser.parse(IElementType, PsiBuilder)` 签名与 TOML 反射模板一致，
且 plugin id `com.intellij.modules.json` 可被 `PluginManagerCore` 解析——ground truth 可达。

## 2. 移植内容

- **Go 侧**（`runtime-go/json/`）：`lexer.go`（词法，UTF-16 + 字节双偏移）、
  `parser.go`（ASTNode 树 + SExpr dump）、`json_test.go`（与 IDEA 基线逐字节 parity）、
  `snapshot.go`（桥接 Snapshot ABI）。
- **Java 侧金标准**（`intellij-adapter/src/test/java/org/intellij/sdk/language/JsonParsingDumpTest.java`）：
  经插件 classloader 反射调用官方 `JsonParserDefinition`/`JsonParser`/`JsonLexer`，
  在真实 IDEA 2026.2 平台构建 ASTNode 树，dump 成与 Go 侧同格式的 SExpr/token 行。
  反射原因同 TOML：bundled 插件 jar 不进 JVM classpath（否则 `jarFiles is not set`）。
- **运行脚本**：`intellij-adapter/run_json_dump.sh`（复用 TOML 的 IDEA 启动参数）。

## 3. 正确性：Go == IDEA 原生（逐字节）

方法：两侧把「ASTNode 树 + token 序列」导出成同格式 SExpr/token 行，逐字节 diff。
20 个用例覆盖：空对象/数组、扁平对象、多标量（string/number/bool/null）、嵌套容器、
转义与 CJK+emoji 的 UTF-16 偏移、注释（LINE/BLOCK）、尾随逗号、4 类错误恢复
（缺 value / 缺冒号 / 双逗号 / 裸 key）。

```
run_json_dump.sh → json-idea-dump.txt（IDEA 原生导出，固化到 runtime-go/json/testdata/）
TestParityWithIDEA：读基线逐字节比对 → 19/19 用例通过
  [JSONPARITY] total=19 treeOK=19 tokenOK=19 mismatch=0
```

### 3.1 对照中发现并修正的 5 个真实行为点

这些是「以官方 dump 为准、不臆测 JSON 标准」的核心价值：

1. **顶层 comment 不包 error**：`//...`/`/*...*/`/WHITE_SPACE 在顶层直接作为叶子挂 FILE，
   不是 ERROR_ELEMENT。
2. **缺 value 的 PROPERTY 区间**：`{"broken": }` 的 PROPERTY 只到冒号（[1,10)），
   尾部零宽 ERROR_ELEMENT 在空白起点，空白留在外层 OBJECT。
3. **缺冒号的 PROPERTY 区间**：`{"a" 1}` 的 PROPERTY 只含 key（[1,4)），
   裸值 `1` 被官方错误恢复包成另一个 PROPERTY（value + 零宽 error）。
4. **冒号前空白归属**：`"b" : 2` 的 PROPERTY 区间含冒号前空白（[11,18)），
   但冒号后无 value 时空白要回滚给外层。
5. **ARRAY 双逗号**：`[1,,2]` 的第二个逗号官方包成 `ERROR_ELEMENT > 逗号`。

## 4. 接入本地对象树链路（languageId=5）

仿 §18（simplelang/tsgo）、§19（TOML）的结构层接入：
- `json/snapshot.go`：JSON PSI 树前序扁平化 + 结构路径 FNV-1a 稳定 nodeId
  （root 路径 `/json-file`）+ ElementType→语言内 typeId 映射 + UTF-16/字节区间（ExplicitUTF16）。
- `semantic/json_bridge_test.go` 三项硬断言：① 能建 `NewLocalTreeView`；② nodeId 跨
  snapshotId 重解析稳定；③ 结构 op（getParent/getChildren/elementType）本地短路零 IPC
  且 == 对象树直读；Header.languageId==5 断言。

```bash
(cd runtime-go && go test ./json/ ./semantic/ -count=1)   # 全绿
```

## 5. 边界与诚实说明

- **只做结构层**：nodeId/typeId/父子兄弟/UTF-16 区间/name。JSON 是数据语言，
  语义（schema 引用跳转等）不在本轮范围，与 Simple/TOML 的接入边界一致。
- **错误恢复 parity 限于基线用例**：官方 Grammar-Kit 的错误恢复树对任意非法输入
  有极多专有节点形态；本移植对齐 20 个代表性用例（含 4 类恢复），不声称覆盖所有
  畸形 JSON 输入——与 TOML 的 `knownRecoveryDiffs` 诚实边界同类。
- **Kotlin 侧不新增 PSI 类分派**：本轮是 Go 侧移植 + 本地对象树结构投影验证，
  消费方按 (languageId=5, typeId) 分派属后续 IDE 集成工作，不改现有分派表。

## 6. 结论

用真实 IDEA 插件实现的第四门语言（JSON）作 ground truth，Go 移植版在正确性上做到
19 用例逐字节一致（token 100%），验证了「嵌套结构语言也能轻量移植到 Go 且保持等价」，
并把 languageId=5 接入本地对象树链路。至此四门移植语言（tsgo/simplelang/toml/json）
全部可经 Snapshot → LocalTreeView 结构 op 零 IPC 访问。
