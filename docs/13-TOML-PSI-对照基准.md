# 13 · 复杂语言 IDEA PSI → Go 移植对照（Phase 13，20261208）

> 承接 Phase 12（docs/11）：Simple Language 只有 `key=value`，太简单。用户要求「找一个复杂点的语言，移植再试下」。
> 本篇选 **TOML**（IDEA 2026.2 官方 bundled 插件 `org.toml.lang`），移植词法+语法到 Go，
> 在真实 IDEA 平台导出原生 PSI dump 作 ground truth，逐字节验证正确性，并对照纯解析速度。

## 1. 为什么选 TOML

| 维度 | Simple Language（Phase 12） | TOML（本篇） |
|---|---|---|
| 语法结构 | 单层 `key=value` | 表头 `[t]` / 数组表 `[[t]]` / 内联表 `{k=v}` / 数组 `[1,2]` / 点分隔 key |
| 标量类型 | VALUE 一种 | BASIC_STRING / LITERAL_STRING / MULTILINE_BASIC / MULTILINE_LITERAL / NUMBER / BOOLEAN / DATE_TIME 共 7 种 |
| token 特殊性 | 单一 VALUE | **上下文双关**：`BARE_KEY_OR_NUMBER`、`BARE_KEY_OR_BOOLEAN` 在 key 位与 value 位 remap 成不同 elementType |
| 错误恢复 | 无 | 非法裸键产生 BAD_CHARACTER + ERROR_ELEMENT |
| 缩进/模式 | 无 | 注释、换行归属、双关 remap 均需与官方 PsiBuilder 行为一致 |

选择标准与 Phase 11 一致：必须是**真实用 IDEA PSI 框架实现**的语言（非 tree-sitter 等通用生成器），
且官方实现可被当作权威 ground truth。TOML 是 IDEA 2026.2 bundled 插件，源码不可得时用**平台真实类**
（经插件 classloader 加载）运行——比源码拷贝更贴近线上行为。

## 2. 移植内容

- **Go 侧**（`runtime-go/toml/`）：`lexer.go`（词法+UTF-16 偏移）、`parser.go`（语法树+dump）。
  5 项 Go 单测（`toml_test.go`）。
- **Java 侧金标准**（`intellij-adapter/src/test/java/org/intellij/sdk/language/TomlParsingDumpTest.java`）：
  通过插件 classloader 反射调用官方 `TomlLexer` / `TomlParser` / `TomlParserDefinition`，
  在真实 IDEA 平台构建 ASTNode 树（继承 `BasePlatformTestCase`）。
- **为何反射**：TOML 是 bundled 插件，jar 若同时出现在 JVM classpath 与 plugins 目录，
  IDEA 2026.2 报 `jarFiles is not set for PluginMainDescriptor`。运行 classpath 不含插件 jar，
  经插件 classloader 加载——与本项目 Remote PSI 插件的运行方式一致（`run_platform_test_262.sh`）。

## 3. 正确性：Go == IDEA 原生（逐字节）

方法：两侧把「ASTNode 树 + token 序列」导出为**同格式 SExpr / token 行**，逐字节 diff。
7 个用例覆盖：基础键值、表头、数组表、内联表+数组、多标量、注释+点分隔 key+多行字符串、CJK+emoji 错误恢复。

```
run_toml_dump.sh → testdata/idea-dump.txt（IDEA 原生导出）
TestParityWithIDEA：读基线逐字节比对 → PASS
```

### 3.1 对照中发现并修正的 5 个真实行为点

1. **双关 token remap**：官方 lexer 把 `42` token 化为 `BARE_KEY_OR_NUMBER`、`true` 为 `BARE_KEY_OR_BOOLEAN`，
   但 PsiBuilder 在 key 位 remap 成 `BARE_KEY`、value 位 remap 成 `NUMBER`/`BOOLEAN`。
   初版未 remap → diff 暴露后修正 `remapLiteral`。
2. **DOT token 的 toString 为空**：`( [13,14) ".")` 而非 `(DOT ...)`；忠实还原 `EDot = ""`。
3. **TABLE 区间与换行归属**：官方 grammar `NewLineKeyValue = NewLine KeyValue`，换行 WS 仅在
   其后紧跟 KEY_VALUE 时属于 TABLE；末尾/下一表头前的换行留在 FILE 层。初版把尾部换行吞进 TABLE → 修正。
4. **inline table / array 无 LITERAL 包裹**：`point = { x = 1 }` 中 INLINE_TABLE 直接作为 KEY_VALUE 子节点；
   ARRAY 内的元素才包 LITERAL。初版一律包 LITERAL → 修正。
5. **错误恢复路径**：`中文键 = "..."` 中第一个 BAD_CHARACTER 包进 ERROR_ELEMENT，其余裸挂；
   随后 `=` 与其后标量也裸挂 FILE（不构造 KEY_VALUE）。

另修复一个 Go 侧性能 bug：`fillText` 初版逐节点从源串开头重扫换算 UTF-16 偏移，O(n²)
（1000 行 300ms）；改为预计算 UTF-16→字节映射表后 O(n)（1000 行 1.2ms，约 250×），parity 仍一致。

## 4. 速度对照：Go 移植版 vs IDEA 原生 TOML

同口径：**纯解析**（lex + parse + 建树），同规模输入 `genTOML(N)`：2 个表头 + 2N 条键值。
Go `-count=3 -cpu=1` 稳态；IDEA 预热后 best-of-5。原始数据见 `docs/idea-psi-benchmark/toml-*.txt`。

| 规模（约行数） | Go 移植版 | IDEA 原生 PSI | Go/IDEA |
|---|---|---|---|
| 10 | 11.7 µs | 165 µs | **快 14×** |
| 100 | 89.7 µs | 476 µs | **快 5.3×** |
| 1000 | 1.2 ms | 2.4 ms | **快 2.0×** |

Go 侧线性扩展（10→1000 行耗时 ~100×）；`LexOnly` 单列（10/100/1000 行 ≈ 3.1/23.7/315 µs）
证明 lexer 本身线性，O(n²) 已消除。

## 5. 诚实边界

- 这是**纯解析、无 IPC** 的对照。IDEA 侧数值含 PsiBuilder/AST 构建的 JVM 分配开销，
  Go 侧含 SExpr 无关的树结构分配；跨运行时（Go 原生 vs JIT JVM）严格同口径不可得。
- 规模是千行级；真实项目 TOML 配置通常更小，速度差异的绝对值意义有限，
  但「Go 移植版不慢于原生」的结论在小/中规模稳定成立。
- TOML 仍是声明式配置语言，无控制流/类型系统；比 Java/Kotlin PSI 仍简单得多，
  不能外推到完整编程语言的语义分析（类型推断、检查）性能。
- **不代表**本项目 Remote PSI 端到端性能（含 Go↔Java 边界、Snapshot 换代、ASTNode 影子层）。
- Kotlin：TOML 插件本身是 Kotlin 实现（IDEA 侧已覆盖）；无独立「Go 对照的 Kotlin 移植版」。

## 6. 复现步骤

```bash
# 1) Go 单测（含逐字节 parity）
(cd runtime-go && go test ./toml/ -v)

# 2) Go benchmark
(cd runtime-go && go test ./toml/ -run '^$' -bench 'BenchmarkFullParse|BenchmarkLexOnly' -benchmem -count=3 -cpu=1)

# 3) IDEA 原生 TOML dump（生成基线，需 IDEA 2026.2 SDK/JDK25）
bash intellij-adapter/run_toml_dump.sh <out-path>
# 复制到 runtime-go/toml/testdata/idea-dump.txt 后跑 parity

# 4) IDEA 原生 benchmark
bash intellij-adapter/run_toml_bench.sh
```

## 7. 结论

用真实 IDEA 插件实现的复杂语言（TOML）作 ground truth，Go 移植版在**正确性**上做到 7 用例逐字节一致
（树+token 全字段），过程中发现并修正 5 个语义行为点 + 1 个 O(n²) 性能 bug；
**速度**上纯解析稳定快 2×–14×（规模越小优势越大）。结合 Phase 12 的 Simple Language，
验证了「IDEA PSI 实现的语言可以从小到复杂轻量移植到 Go 且保持等价」这一命题，
边界如第 5 节所述，不等价于完整语言语义分析或 Remote PSI 端到端性能结论。

## 8. 全语法穷举 parity（20261208 追加）

第 3 节的 7 个固定用例是「点验证」。为满足「全语法穷举」要求，升级为共享清单驱动的穷举对照：

- **用例清单**：`tools/gen_parity_cases.py` 生成 `testdata/parity/toml-cases.txt`，
  每行一条 `Base64(UTF-8)`，共 **1885 例**，覆盖标量全集、key×value×`=` 空白矩阵、
  表头×body、注释/空白位置、错误恢复、多结构混合、标点/残片；旧 7 例作为前缀保留。
- **IDEA 侧**：`TomlParsingDumpTest.readCases()` 读取同一清单，`run_toml_dump.sh`（`-Drpsi.parity.cases`）
  经插件 classloader 在真实 IDEA 2026.2 平台导出 `runtime-go/toml/testdata/idea-dump-exhaustive.txt`（16788 行）。
- **Go 侧**：`runtime-go/toml/exhaustive_parity_test.go` 逐例逐字节比对。

逐例定位差异（`/tmp/treediff2.py` 扁平 token diff）修正了大量官方 PsiBuilder 行为：
`\f` 空白、`BARE_KEY_OR_DATE` vs `DATE_TIME`（纯日期/完整时间）、`0x/0o/0b` 与下划线数字、
小数后指数、time-only 字面量、quoted key、`BARE_KEY` 非 value、双关 token 的 key/value 位 remap、
`=` 后换行归属、裸 `{...}` 恢复、表头嵌套/`[`/`]` 边界、以及**错误恢复态下 token 全部裸挂并保留
原始 elementType、不再构造 LITERAL/ARRAY** 这一核心规律。

**结果（分层）：**

| 层 | 覆盖 | 结果 |
|---|---|---|
| 词法 token 序列 | 1885/1885 | **100% 逐字节一致**（`TestExhaustiveTokenParityWithIDEA`） |
| AST 树 | 1881/1885 严格一致 | 4 例为 IDEA PsiBuilder/Grammar-Kit 内部错误恢复节点差异，见下 |
| 合法 TOML 语法 | 全部 | **100% 逐字节一致** |

4 个已知差异（均为**非法 TOML**，词法一致、仅错误恢复节点不同）在测试内以
`knownRecoveryDiffs` 显式记录并强制 token 层一致，防止回归扩大：

| 用例 | 输入 | 差异 |
|---|---|---|
| 162 | `[{a=1},{b=2}]` | Grammar-Kit 专有 `DUMMY_BLOCK` 恢复节点 |
| 1776 | `[ \n # c\n x=1\n` | 未闭合表头 + COMMENT + KEY 的深度恢复边界 |
| 1868 | `[a]\n@\nb=1` | 完整 TABLE 后孤立 BAD 行的 ERROR_ELEMENT 包裹 |
| 1869 | `k=1\n@\nk=2` | 完整 KEY_VALUE 后孤立 BAD 行的 ERROR_ELEMENT 包裹 |

```bash
(cd runtime-go && go test ./toml/ -run TestExhaustive -v)
# exhaustive token parity OK: 1885 cases
# exhaustive parity OK: 1881 cases strict + 4 known recovery diffs (token layer 100%): 1885 total
```
