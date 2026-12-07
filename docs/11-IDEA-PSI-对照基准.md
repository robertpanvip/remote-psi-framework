# 11 · IDEA 原生 PSI 小语言对照基准（Phase 12，20261208）

> 承接用户诉求：「找一个用 IDEA 实现的语言 PSI，移植为 Go，和原生 Java/Kotlin 比速度与正确性」。
> 本篇回答：选了哪门语言、怎么移植、正确性如何验证、速度差多少、边界在哪。原始数据在 `docs/idea-psi-benchmark/`。

## 1. 为什么选 JetBrains Simple Language

「用 IDEA PSI 框架实现的小语言」的标准答案是 JetBrains 官方 **Custom Language Support Tutorial** 的
**Simple Language**（一门 `.properties` 风格语言），官方提供完整可编译的 Java 插件源码：
`JetBrains/intellij-sdk-code-samples/tree/main/simple_language_plugin`。

| 候选 | 为什么选/不选 |
|---|---|
| **Simple Language（官方）** ✅ | 官方权威、完整 lexer/parser/PSI、语法极小（KEY/SEPARATOR/VALUE/COMMENT/WHITE_SPACE）、有 `SimpleParsingTest` 可作 ground truth |
| tree-sitter | 通用 parser generator，不是 IDEA PSI 实现——与「用 IDEA 实现的语言 PSI」不符（上一轮已纠偏） |
| IntelliJ 内置 Java/Kotlin PSI | 体量大、语义层（类型/检查）复杂，无法轻量移植；不是「小语言」 |
| 第三方小语言插件 | 无官方维护，正确性无权威基准 |

**Kotlin 版诚实说明**：官方教程只有 Java 完整实现，无官方 Kotlin 版 Simple Language 插件。
因此 Java 侧基准 = 官方原版；不存在可对照的「官方 Kotlin 版」。本项目自身的 Kotlin 运行时
（`runtime-kotlin`）是宿主适配层，非语言 PSI 实现，不参与此对照。

## 2. 移植内容

- **Go 侧**（`runtime-go/simplelang/`）：按官方 `Simple.flex` / `Simple.bnf` / `SimpleTypes.java`
  逐条移植词法与语法分析。8 项 Go 单测（`simplelang_test.go`）。
- **Java 侧金标准**（`intellij-adapter/src/test/java/org/intellij/sdk/language/`）：官方
  `SimpleLexer.java`（JFlex 逐字）、`SimpleParser.java`（Grammar-Kit 逐字）、`SimpleTypes` /
  `SimpleElementType` / `SimpleTokenType` 逐字；仅 `SimpleLanguage`/`SimpleMinDefinition`/
  `SimpleLexerAdapter` 是为绕开 Icons/UI 依赖的最小 stub（语义等价，注释标明）。
- PSI 树通过 `PsiBuilderFactoryImpl.createBuilder(def, lexer, src)` + `SimpleParser.parse(...)` +
  `getTreeBuilt()` 在**真实 IDEA 2026.2 平台**构建（`SimpleParsingDumpTest.build()`）。
- `SimpleParsingDumpTest` 继承 `BasePlatformTestCase`——实测发现普通 `TestCase` 下
  `GeneratedParserUtilBase.adapt_builder_` 走 EP 查询会 NPE（Application 未初始化）。

## 3. 正确性对照：Go == IDEA 原生（逐字节）

方法：两侧把「ASTNode/PSI 树 + token 序列」导出成**同格式 SExpr**，逐字节 diff。
覆盖 5 个用例：基础 `key=value`、注释+空白+多属性、裸 key、转义空格 key、CJK+emoji 的 UTF-16 偏移。

```
run_platform_test_262.sh 末尾 [5/5]：
  [PARITY] OK — Go 移植版与 IDEA 原生 PSI dump 逐字节一致
Go 单测 TestParityWithIDEA：读 testdata/idea-dump.txt（IDEA 原生导出）逐字节比对，PASS
平台回归：OK (94 tests)（原 92 + SimpleParsingDumpTest 2 项）
```

### 3.1 对照发现并修正的三个真实 bug（这是对照的核心价值）

1. **WAITING_VALUE 状态不是冗余**：初判 `SEPARATOR` 后的状态切换「对 token 化无影响」，
   但 `foo=bar` 的 `bar` 必须是 VALUE（否则 grammar `KEY? SEPARATOR VALUE?` 无法归约，
   生成的 `ZZ_LEXSTATE` 也分两个 DFA）。修正为 `WAITING_VALUE` 态禁用 KEY 规则。
2. **CRLF 是死分支**：官方 lexer 里所有 `\r/\n` 最终都返回 `WHITE_SPACE`，从不产生 CRLF token；
   grammar 的 `CRLF` 分支永不命中。修正 parser 不再造 CRLF 节点。
3. **WHITE_SPACE 进入 PSI 树**：官方 `SimpleParserDefinition` 未重写 `getWhitespaceTokens()`，
   WHITE_SPACE 不在 PsiBuilder 的 whitespace 集合里，作为普通 leaf 进入树，且 PROPERTY 内部
   SEPARATOR 与 VALUE 之间的空格也属于其 children。首版 Go 实现错误地跳过了 WHITE_SPACE，
   对照 diff 暴露后修正为忠实保留。

另修复一个 Go 侧性能 bug：`fillText` 初版逐节点从源串扫描算 UTF-16 偏移，O(n²)
（1000 行 47ms）；改为拼 children 文本后 O(n)（1000 行 0.39ms，120× 提速），且 parity 仍一致。

## 4. 速度对照：Go 移植版 vs IDEA 原生 PSI

同口径：**纯解析**（lex + parse + 建树），同一份 `genProps(N)` 输入，均为稳态（Go `-count=3`；
IDEA 200 次预热 + best of 5）。原始数据见 `docs/idea-psi-benchmark/{go-bench.txt,idea-bench.txt}`。

| 规模（行数） | Go 移植版 | IDEA 原生 PSI | Go/IDEA |
|---|---|---|---|
| 10 | 4.1 µs | 8.9 µs | **快 2.2×** |
| 100 | 38 µs | 75 µs | **快 2.0×** |
| 1000 | 385 µs | 750 µs | **快 1.9×** |

Go 侧线性扩展（10→1000 行耗时 ~94×，与输入规模一致）；`LexOnly` 单列（10/100/1000 行
≈ 1.4/13.9/139 µs），证明 lexer 本身线性。

### 4.1 诚实边界

- 这是**小语言、纯解析、无 IPC** 的对照。IDEA 侧数值含 PsiBuilder/AST 构建的 JVM 分配开销，
  Go 侧含 SExpr 无关的树结构分配；两者都做了预热，但跨运行时（Go 原生 vs JIT JVM）严格同口径不可得。
- **不代表**本项目的 Remote PSI 端到端性能：后者还要跨 Go↔Java 边界、Snapshot 换代、
  ASTNode 影子层，开销主导因素是 IPC 与换代链路（见 docs/08、docs/tsgo-inprocess-evidence）。
- 规模是玩具级（≤1000 行）；万级文档、真实语言（TS/Java）的 parser/checker 量级不同，不外推。
- Kotlin：无官方对照实现，未测。

## 5. 复现步骤

```bash
# 1) Go 单测（含 TestParityWithIDEA，读 testdata/idea-dump.txt）
(cd runtime-go && go test ./simplelang/ -v)

# 2) Go benchmark
(cd runtime-go && go test ./simplelang/ -run '^$' -bench 'BenchmarkFullParse|BenchmarkLexOnly' -benchmem -count=3 -cpu=1)

# 3) IDEA 原生 dump（生成基线，需 IDEA SDK/JDK25，见脚本内 ART 路径）
bash intellij-adapter/run_idea_dump.sh <out-path>

# 4) IDEA 原生 benchmark
bash intellij-adapter/run_idea_bench.sh

# 5) 全套平台回归 + 末尾自动 parity diff（Go dump vs IDEA dump）
bash intellij-adapter/run_platform_test_262.sh   # OK (94 tests) + [PARITY] OK
```

## 6. 结论

用官方 IDEA PSI 实现的小语言作 ground truth，Go 移植版在**正确性**上做到逐字节一致（5 用例，
树+token 全字段），并在对照过程中发现并修正了 3 个真实语义 bug + 1 个性能 bug；
**速度**上纯解析稳定快约 2×。这验证了「IDEA PSI 实现的小语言可以轻量移植到 Go 且保持等价」
这一命题，但不等价于真实语言/端到端 IDE 性能结论——边界如上。
