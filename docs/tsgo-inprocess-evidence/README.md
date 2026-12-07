# fork tsgo、不用 LSP 模式直调：可行性实测报告（20261207）

> 问题：能不能 fork 一个 tsgo，不用 LSP 模式跑通？
> 结论：**能 fork、能跑通、已实测**。但是否值得，取决于能否承担「长期维护一个 115 万行的上游 fork + API 未定」的代价。
> 对本项目当前的 Remote PSI 架构，建议是：**技术上可行，工程上暂不作为主路径**；
> 若目标是「Go 拥有 AST、Java 零复制访问」，fork 直调反而是比 LSP 更合适的底座——详见 §5 决策。
>
> **性能追问见 [PERF.md](PERF.md)**：进程内诊断 µs 级（vs LSP ~9ms），JSON 封装仅 +0.7µs；
> 「能不能比上原生」分引擎/跨进程 API/CLI 三层回答。

---

## 1. 为什么之前的结论「不能直调」现在不成立了

docs/07 R23 的原结论是：**外部 Go 程序无法 import tsgo 的 `internal/*` 包**
（`use of internal package ... not allowed`），所以只能走 `tsc --lsp --stdio` 子进程。

这个结论只在「把 tsgo 当外部依赖」时成立。**fork 是另一条路**：
fork 后我们的调用代码位于 `github.com/microsoft/typescript-go` 模块树**内部**，
Go 的 internal 可见性规则恰好允许同模块内自由 import。R23 的限制自动消失。

## 2. 关键发现：tsgo 已有进程内 API 层，LSP 只是它的一个传输外壳

实测读源码（commit 取 main，20261207）发现 tsgo 内部有两层：

| 层 | 包 | 作用 | 是否进程内可调 |
|---|---|---|---|
| 语义引擎 | `internal/project` `internal/checker` `internal/ast` `internal/ls` | 诊断/补全/跳转/引用/重命名/类型/符号 | ✅ 是 |
| **进程内 API** | `internal/api` — `Session` | 把上面能力封装成 137 个 `HandleRequest(method, json)` 方法 | ✅ 是 |
| 传输外壳 A | `internal/api.StdioServer` (`cmd/tsgo --api`) | 把 Session 包在 MessagePack/JSON-RPC + stdio/pipe 上 | 仅传输 |
| 传输外壳 B | `internal/lsp.Server` (`cmd/tsgo --lsp`) | 把同一引擎包在 LSP JSON-RPC 上 | 仅传输 |

证据（`internal/api/server.go`）：
```go
projectSession := project.NewSession(&project.SessionInit{...})
session := NewSession(projectSession, &SessionOptions{...})   // ← 纯 Go 对象
...
return conn.Run(ctx)                                          // ← stdio 只是外壳
```

`internal/api/proto.go` 中 137 个 Method 常量覆盖了我们桥接需要的全部能力：
`getSemanticDiagnostics`、`getCompletionsAtPosition`、`getReferencesToSymbolInFile`、
`getReferencedSymbolsForNode`、`getSymbolAtLocation`、`getTypeAtPosition` 等。

**结论**：LSP 和 `--api` stdio 都只是「把 Session 接到字节流上」。fork 后直接 new Session 调 HandleRequest，
就绕过了全部进程间传输——这正是用户一直想要的「两边都能操作、数据不用来回序列化」的形态。

## 3. 实测：进程内直调跑通（无子进程 / 无 LSP / 无 stdio / 无网络）

复现脚本：`docs/tsgo-inprocess-evidence/verify_inprocess.sh`
demo 源码：`docs/tsgo-inprocess-evidence/inprocess_probe.go`

demo 在 fork 仓库内新增 `cmd/inprocess-probe`，用内存 FS（`vfstest.FromMap`）
构造 project.Session，然后只对 `api.Session.HandleRequest` 发 JSON 参数：

```
[OK] updateSnapshot: snapshot=1 projects=1
[OK] project=/home/projects/p/tsconfig.json
[OK] semantic diagnostics: 2 条
     TS2322 @67-72: Type 'number' is not assignable to type 'string'.
     TS2304 @94-105: Cannot find name 'unknownFunc'.
[OK] completions: 52 条
     toString / charAt / charCodeAt / concat / indexOf / lastIndexOf ...
=== 进程内直调成功：无 LSP 子进程、无 stdio、无网络 ===
```

这与现有 LSP 桥接端到端测试（`TsgoRpcTest`，20/20）拿到的是同类真实结果。
进程检查确认：demo 运行期间没有派生任何 `tsc`/`tsgo` 子进程。

### 复现环境注意
- tsgo main 的 `go.mod` 要求 **Go 1.26**（本机原 1.21.4 不够）；脚本用阿里云镜像装 Go 1.26.11 到 artifact 目录。
- GitHub 直连常返回 502；脚本用 `git -c http.version=HTTP/1.1 clone --depth 1 --filter=blob:none` 成功绕过。
- 官方 README 明确标注 API 状态为 **`not ready`**，且仓库将在 2026 年 9 月归档、迁到 `microsoft/TypeScript`。

## 4. fork 的真实代价（不能只看「跑通了」）

| 维度 | 数据 / 事实 | 影响 |
|---|---|---|
| 代码规模 | 55,535 文件、约 115.6 万行 Go | fork 后需自行 rebase 上游，升级成本极高 |
| 上游状态 | 仓库 2026-09 归档，开发迁至 `microsoft/TypeScript` | fork 点要重新选，持续的合并冲突可预期 |
| API 稳定性 | README 标注 API `not ready`，无兼容性承诺 | 137 个 method 的参数/返回随时可能变 |
| 构建依赖 | Go 1.26、1 个 submodule、3 个代码生成器、lib.d.ts 生成 | CI/跨平台（尤其 Windows）维护面扩大 |
| 许可证 | Apache-2.0 | 可商用可修改，需保留声明；无法律障碍 |

换言之：**技术上零障碍，工程上是「接手一个正在剧烈演进的大型编译器项目」**。

## 5. 决策建议（结合项目长期目标）

用户的长期目标是「Go 拥有 AST，Java 零复制访问；数据走共享内存，复杂操作走命令通道」。
按这个目标分两种路线：

### 路线 A：维持现状（LSP/stdio 桥接 + 共享内存命令环）—— 推荐短期
- 现状已跑通：tsgo 子进程 + 语义 RPC + SharedMemory + 命令环，端到端 20/20、平台 72 tests。
- 语义计算留在子进程，稳定性由「进程隔离」天然保证（编译器 panic 不会拖垮 Go server）。
- 缺点：语义请求有序列化开销；但已通过异步预取 + 本地缓存把 EDT 阻塞消除。

### 路线 B：fork tsgo 做进程内引擎 —— 适合作为「Go 拥有 AST」的终局
- 本篇实测已证明可行：把 `internal/api.Session` 直接嵌进 Go 后端，LSP 与 stdio 全部消失。
- 与共享内存天然契合：Session 产出的 `*ast.SourceFile` / `checker.Type` 在 Go 进程内，
  可直接把 token/AST 视图写入 arena，Java 侧零复制读；复杂语义走现有命令环。
- 代价：§4 的长期维护成本；且要把当前 `tsgo.Service`（LSP）改造成薄封装。

### 建议
- **短期**：不 fork。当前桥接已满足「语义准确 + 不阻塞 + 可验证」，把精力放在共享内存多文档/并发（R37/R38）等已识别缺口上。
- **触发 fork 的条件**：当「零复制 AST 访问」成为硬需求（例如要支持依赖真实 AST 的 PSI API），
  或 LSP 序列化成为实测瓶颈时，再启动 fork，并把 fork 点选在迁仓后的 `microsoft/TypeScript` 稳定版本上。
- 无论哪条路，本篇的 `internal/api.Session` 分析都说明：**「不用 LSP」从来不是技术问题，而是工程取舍问题。**

## 6. 对现有文档的影响
- R23 需要补一句：「fork 后 internal 限制不适用，进程内直调已实测可行（本篇）」，避免未来误判为「完全不可能」。
- 现有 LSP 桥接保持不变，本篇作为独立的「可行性储备」证据归档，不改动生产代码。
