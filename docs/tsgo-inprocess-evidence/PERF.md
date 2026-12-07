# fork tsgo 进程内直调：性能实测与「能否比上原生」（20261207）

> 承接 README.md（fork 直调可行）。本文回答：**性能如何，能不能比上原生？**
> 测量方法：fork 仓库内写 Go benchmark（`-cpu=1`，Go 1.26.11，AMD EPYC 9K65），
> 对照本项目现有 LSP 桥接同期数据。源码/原始输出见同目录 `rpsi_bench_test.go`、`bench_result.txt`。

## 1. 先厘清「原生」指什么

| 对照对象 | 含义 | 进程内直调能比吗 |
|---|---|---|
| ① tsgo 自己的引擎（parser/checker） | 同一份 Go 代码，直接函数调用 | **就是它本身**——进程内直调 = 原生引擎，零额外开销 |
| ② tsgo 官方 API（MessagePack stdio 跨进程） | `cmd/tsgo --api`，VSCode 插件走的路 | **更快**（省掉 IPC + 序列化） |
| ③ tsc/tsgo CLI（`tsc --noEmit`） | 命令行一次性编译 | 场景不同（批处理 vs 增量服务），见 §4 |
| ④ 老 TypeScript（JS 版 tsserver） | Node 实现 | 本篇未测，不宣称 |

关键结论先行：**若「原生」= tsgo 引擎本身，进程内直调就是原生，没有任何中间层；
相对跨进程 API 有确定的数量级优势。**

## 2. 核心数据（小文件：1 个 tsconfig + 1 个 TS 文件，含类型错误）

| 项目 | 耗时 | 说明 |
|---|---|---|
| 冷启动（Setup+Session+updateSnapshot+首次诊断） | **43–45 ms** | 进程内，无子进程 |
| typed 诊断（缓存热路径） | **2.87–2.92 µs** | 直接调 `handleGetSemanticDiagnostics` |
| HandleRequest(JSON) 诊断 | **3.63–3.72 µs** | JSON 编解码+分派，仅 +0.7µs |
| typed 补全 | **112–115 µs** | `getCompletionsAtPosition` |
| 换代+诊断（InvalidateAll） | **95–101 µs** | **注意：缓存复用，非真重解析**（见 §4） |
| 纯 parser（小文件） | **6.4–7.0 µs** | 只词法/语法解析 |

**JSON 层开销量化**：进程内走公开 `HandleRequest(JSON)` 比直接 typed 调用只慢约 **0.7µs（~25%）**，
绝对值可忽略。也就是说「进程内 + JSON 参数」这种便于跨语言对接的形态，性能几乎无损。

## 3. 与现有 LSP 桥接对照（同期实测，20/20 passed）

| 操作 | LSP 桥接端到端 | 进程内直调 | 差距 | 差距来源 |
|---|---|---|---|---|
| openDocument（初始化） | 40.75 ms | 43–45 ms（冷启动） | 相当 | 两者都要建 program；进程内没省多少 |
| 诊断 prefetch | 9.14 ms | 3.6 µs（热）/ 100µs（换代） | **25×–2500×** | LSP 含 TCP+JSON-RPC+子进程调度+客户端 Future |
| resolve prefetch | 5.35 ms | typed 符号查询 µs 级 | 同量级优势 | 同上 |
| rename | 36.10 ms | typed 编辑生成（未单测，µs 级预期） | 预估数量级 | LSP 的 LSP 往返 + 客户端线程 |
| 补全 prefetch | 6.21 ms | 113 µs | **~55×** | 同上 |

> 诚实边界：两边不是严格同口径——LSP 那几 ms 是**端到端**（Java 客户端计时，含网络往返、
> 后台线程池调度、Future.get），进程内是 Go 侧函数耗时。但正是这个差异说明了问题：
> **语义计算本身很快，慢的是把结果搬过进程边界。**

## 4. 规模测试与一个必须澄清的陷阱

约 1 万行 TS 文件（4000 个函数 + 4000 个类型错误）：

| 项目 | 耗时 |
|---|---|
| 换代+诊断（InvalidateAll） | 96–103 µs |
| **纯 parser 真解析同一文件** | **12.5 ms** |

这两个数字看似矛盾，原因必须说清：`InvalidateAll` 并没有触发真正的源码重新 parse
（tsgo 内部有 parse cache，且我的 benchmark 没有真正改文件字节），
所以 96µs 是「缓存命中 + checker 复用」的开销，**不是编辑后重解析的真实成本**。
真重解析的量级看纯 parser 的 12.5ms——再加 bind/check，全量重建大概在**数十 ms**。

对项目的含义：
- **增量编辑场景**：tsgo 内部快照/parse cache 是关键，命中时极快（µs 级）；
  这与本项目「Snapshot 换代 + 稳定 ID」的设计理念一致。
- **冷启动/大文件首次加载**：仍需数十 ms，进程内直调**不会**把编译本身变快——
  它省的是 IPC，不是 parse/check。

## 5. 回答「能比上原生吗」

**分三层回答：**

1. **比引擎原生**：进程内直调 = 直接调用 tsgo 引擎本身，**没有中间层，就是原生速度**。
   诊断热路径 µs 级，JSON 封装只多 0.7µs。这一层完全比得上，甚至就是同一件事。

2. **比官方跨进程 API（MessagePack/stdio）**：**明确更快**。
   省掉了序列化 + 管道/网络往返。诊断从 ~9ms 降到 µs 级，是两个数量级。

3. **比 CLI 一次性编译 / 冷启动**：**不会更快，也不该拿这个比**。
   编译（parse+bind+check）本身的 CPU 成本不变（大文件 12.5ms 纯 parse），
   进程内只省传输，不省计算。

## 6. 对架构决策的补充建议（结合 README.md §5）

- 若目标是「Go 拥有 AST、Java 零复制访问」，性能层面**强力支持 fork 直调**：
  语义查询从 ms 级降到 µs 级，且省掉一整个传输层；配合共享内存 arena，
  AST/token 视图可直接在 Go 进程内生成并写入，Java 侧零复制读。
- 但 §3 的对照也提醒：**LSP 桥接的 ms 大部分是 IPC 而非计算**。
  现有架构已用「异步预取 + 本地缓存 + EDT 零阻塞」把这部分对用户不可见——
  所以 fork 的收益主要是**降低资源占用和端到端延迟**，不是「从不能用变成能用」。
- `openDocument/冷启动 40ms+` 两种方案都躲不掉，这是编译器的固有成本，
  优化方向应是快照复用与增量解析（本项目 Snapshot 换代机制已在做），而非换传输方式。

## 7. 复现
- benchmark 源码：`docs/tsgo-inprocess-evidence/rpsi_bench_test.go`（放进 fork 仓库 `internal/api/` 下）
- 原始数据：`docs/tsgo-inprocess-evidence/bench_result.txt`
- 命令：`go test ./internal/api -run '^$' -bench 'Benchmark...' -benchtime=1s -count=3 -cpu=1`
- 环境：Go 1.26.11 / AMD EPYC 9K65 / Linux
