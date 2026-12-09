# 17. PSI 全句柄 byId 协议 —— Kotlin 建树 + Go 只传 id（2026-12-08 / 12-09 Kotlin 化）

> 分支：`research/pk-builder-native-ast`
> 状态：**可跑 PoC 完成，executor 已接真实 PSI 树，byId 链服务端已全面 Kotlin 化**。
> Kotlin 原生 PSI 树 6/6 byId 测试通过；真实 executor 端到端 5/5；Go 纯整数线协议 4/4；
> Go→Kotlin 跨进程 3/3；原语义生态 7/7 无回归。
> **2026-12-09 用户锁定**：不写 Java，全改 Kotlin；树由 Kotlin 维护，`resolveById`/
> `getReferencesById` 走 Kotlin 的 `PsiReference` 是**正确归属**（撤回此前"语义搬到 Go"的建议）。

## 1. 用户锁定的四条（本方案的不可变约束）

1. **Kotlin 建树**：Go 输出词法/语法事件，Kotlin 用 `PsiBuilder` 消费事件建**原生 PSI AST**
   （`docs/15` 已跑通 Simple 7/7、TOML 4/4）。树的所有权在 IntelliJ/Kotlin 侧。
2. **PSI 方法全部 byId**：把 PSI 的导航/语义方法全部改造成 `id → id` 签名。
3. **Go 只传 id**：跨语言边界的参数只有 uint64 id。
4. **Go 只得到 id**：返回值里的 PSI 元素也全是 id。文本/坐标由 Go 本地 Snapshot 读取，
   不进协议。id = `NodeRecord.NodeID` / PSI 元素创建时分配的唯一句柄。

> 澄清记录：曾确认"是否连字符串也分配 id"——答案是 **id 就是 PSI 元素的唯一 id**，
> 字符串类标量不属于 PSI 元素，Go 本地已有 SourceText，故不进协议。

## 2. 为什么这样能"和 PSI 一样"

Java 建的树是真原生 AST（`ASTNode.getPsi()` 按 elementType 语言查 `ParserDefinition.createElement`），
`PsiTreeUtil`、`PsiReference`、`getReferences()`、具体 PSI 类分派全部原生可用（`docs/15`）。
byId 门面只是在这棵原生树外面套一层"整数句柄"：所有 `PsiElement` 返回值都换成 id，
Go 拿着 id 等价于拿着 PSI 元素的引用。因此功能与原生 PSI 完全一致，只是引用形式变成整数。

## 3. id 分配与注册表

- `PsiHandleRegistry`（`intellij-adapter/.../semantic/PsiHandleRegistry.kt`）：
  AST 前序遍历给每个节点分配 id（根=0），维护 `id ↔ ASTNode` 双向映射。
- **关键坑（已修）**：不能用 `PsiElement.getChildren()` 遍历——它跳过叶子 token
  （KEY/SEPARATOR/VALUE），导致引用节点注册不到。必须走 `ASTNode.getFirstChildNode()`。
  叶子节点的 `getPsi().getNode()` 与原 ASTNode 可能不是同一对象，故注册表**核心存 ASTNode**，
  elementType 判定一律走 ASTNode。
- 实测：源码 `foo=bar\nbar=foo\nbaz=qux` 注册到 **15 个 id**（FILE + 3 PROPERTY +
  每 PROPERTY 的 KEY/SEP/VALUE + 2 WHITE_SPACE），与 Snapshot NodeRecord 一一对应。

## 4. byId 方法映射表（PSI 方法 → byId 门面）

命名严格对齐 PSI 原生方法：**原名 + `ById` 后缀**（用户 2026-12-08 确认，如
`getParentById`、`getNextSiblingById`）。

| PSI 原生方法 | byId 方法（原名+ById） | 返回 |
|---|---|---|
| `PsiElement.getParent()` | `getParentById(id)` | `id` |
| `PsiElement.getChildren()` | `getChildrenById(id)` | `id[]` |
| `getFirstChild()/getLastChild()` | `getFirstChildById/getLastChildById(id)` | `id` |
| `getNextSibling()/getPrevSibling()` | `getNextSiblingById/getPrevSiblingById(id)` | `id` |
| `getContainingFile()` | `getContainingFileById(id)` | `id` |
| `PsiTreeUtil.findChildrenOfType` | `findChildrenOfTypeById(id, typeName)` | `id[]` |
| `PsiReference.resolve()` | `resolveById(id)` | `id`（引用元素→声明元素） |
| `getReferences()` / FindUsages | `getReferencesById(id)` | `id[]`（声明→引用元素） |
| `PsiReference.isReferenceTo()` | `isReferenceToById(id, targetId)` | `bool`（status 编码） |

> 标量辅助 `getTextRangeById/getElementTypeById/getNameById/getTextById` 仅用于对拍验证，
> 生产路径里 Go 从 Snapshot 读。Go 操作码同步命名为 `OpGetParentById`、`OpResolveById` 等。

## 5. 纯整数线协议（`runtime-go/semantic/byid_protocol.go`）

请求：`[u32 op][u32 argc][u64 arg]...`；响应：`[u32 status][u32 idCount][u64 id]...`。
全 8 字节对齐、零字符串、可零拷贝写入 SPSC 环。操作码 1–11 与上表一一对应，
`NULL_ID = 0xFFFFFFFFFFFFFFFF`。

> 传输方向说明：现有 `ShmCommandChannel` 是 Java 写请求/Go 写响应（Java 为 client）。
> byId 场景相反（Go 调 Java 的 PSI 方法），SPSC 单生产者单消费者，需要另一对反向环。
> **反向环已打通（2026-12-08 续）**：新增 `CreateArenaWithById` 建反向 SPSC 环
> （Go→Java 请求 / Java→Go 响应，纯整数帧），Go 客户端 `ByIdClient`、Java 服务端
> `ByIdCommandServer` 均已实现。**真实跨进程验证 3/3 通过**（`run_byid_cross.sh`）：
> Go 发 `getParentById(4)`/`resolveById(4)`/`getChildrenById(0)`，Java 回应 `[6]`/`[6]`/`[1,6,11]`。
> 注意这次跨进程用的是**探针假表**（硬编码 `resolve(4)=6`）；真实树 executor 见 §8。

## 5b. executor 从假表换成真实 PSI 树（2026-12-08 续）

跨进程探针 `ByIdServerProbe` 里 `resolve(4)=6` 是硬编码假表，证明的是**传输链路**；
本轮把 `ByIdCommandServer.ByIdExecutor` 换成接真实树的 executor：

- **`RealPsiByIdExecutor`（test/semantic）**：持 `PsiFile` + `PsiHandleRegistry` + `PsiByIdService`，
  实现 `ByIdExecutor` 全部 9 个方法。构造时对真实 PSI 树做 AST 前序遍历绑定 id（根=0）；
  **每个方法在 IDEA 读锁内执行**——真实 PSI 访问必须在读线程，假表无此约束。
- **门面零语言代码**：`PsiByIdService` 的引用来源改为注入 `ReferenceProvider`
  （默认 `PsiElement::getReferences`，Simple 测试注入 `SemanticUtil::referencesFor`）。
  main/test 不再硬编码任何语言语义。
- **同一分派逻辑**：`ByIdCommandServer.dispatch(byte[])` 把「解码纯整数帧 → 调 executor → 编码 id[]」
  从 `handleOne` 抽出，`pollOnce/start` 的环路径与进程内真实树测试共用同一段 op 分派。
  因此真实树测试里的命令帧与 Go 跨进程命令帧走完全相同的处理链。
- **端到端实测 5/5**（`PK_POC_TESTS=RealPsiByIdExecutorTest`）：真实树绑定 15 句柄、
  `VALUE#4 → PROPERTY#6`（断言 decl 是真实 `SimplePropertyElement` 且 `getName()=="bar"`，
  假表给不出）、导航 children=5、引用回解、读锁已观察。

## 6. 实测（2026-12-08）

```
Java 建树 byId（IDEA 2026.2，PK_POC_TESTS=PsiByIdHandleTest）：
  [BYID] indexed elements=15
  [BYID] OK uniqueness for 15 handles
  [BYID] OK navigation: children=5
  [BYID] OK findChildrenOfType: 3
  [BYID] OK resolve: VALUE#id=4 -> PROPERTY#id=6
  [BYID] OK references: PROPERTY#id=6 refs=1
  [BYID] OK go-facing: value#4 -> decl#6 -> usages=1 range=[8,15]
  OK (6 tests), real assertion failures = 0

Go 纯整数线协议（go test ./semantic）：
  TestByIdRequestRoundTrip / TestByIdResponseRoundTrip /
  TestByIdWireIsPureIntegers / TestGoFacingByIdOnly  全部 PASS

真实 executor 端到端（PK_POC_TESTS=RealPsiByIdExecutorTest）：
  [REAL-EXEC] OK id-binding: 15 handles on real PSI tree
  [REAL-EXEC] OK navigation: children=5
  [REAL-EXEC] OK resolve: VALUE#4 -> PROPERTY#6   (decl 是真实 SimplePropertyElement)
  [REAL-EXEC] OK references: decl#6 refs=1
  [REAL-EXEC] OK read-lock observed on byId dispatch
  OK (5 tests), real assertion failures = 0

跨进程假表（run_byid_cross.sh）：Go↔Java 同一 arena，3/3，全程 uint64 id
回归：SemanticEcosystemTest OK (7 tests), PsiByIdHandleTest OK (6 tests), failures = 0
```

## 7. 与 `docs/16` 进程内 LSP 方案的关系

`docs/16` 是另一条路线（语义全在 Go、进程内直调 tsgo、Java 零语言代码）。
本 `docs/17` 是用户重新锁定后的路线：**Kotlin 建原生 PSI 树 + PSI 方法 byId 化 + Go 只传 id**。
两条路线都满足"功能与 PSI 一致"，但树的所有权与 id 语义不同；当前分支以**本方案为准**。
2026-12-09 起本方案的树操作侧由 Java 改写为 Kotlin（见 §8b），但架构约束不变。

## 8. 已完成（2026-12-08 续：反向环桥接 + 真实树 executor）

1. ✅ 反向 SPSC 环：`CreateArenaWithById` 在 GlobalHeader reserved 区（112+）加
   `byIdReq/Resp` 偏移，Go 写请求 / Java 写响应，纯整数帧，旧 reader 零回归。
2. ✅ Go 客户端 `semantic.ByIdClient`（`Call/CallParent/CallResolve/CallChildren`），
   复用 `byid_protocol.go` 的纯整数编解码。
3. ✅ Java 服务端 `dev.remotepsi.psi.ByIdCommandServer`，`ByIdExecutor` 接口注入
   （getXxxById 全 id 签名），`pollOnce()` / `start()` 两种驱动；`dispatch(byte[])` 抽出
   同一分派逻辑供进程内真实树测试复用。
4. ✅ 真跨进程验证 `intellij-adapter/run_byid_cross.sh`：Java server + Go client 连同一 arena，
   3/3 通过，全程只有 uint64 id 过环（当轮用探针假表）。
5. ✅ **executor 换成真实 PSI 树**：`RealPsiByIdExecutor` 持真实 `PsiFile`，IDEA 读锁内执行，
   端到端 5/5（真树绑定/resolve/navigation/references/读锁）。
6. ✅ **门面零语言代码**：`PsiByIdService` 引用来源改为注入 `ReferenceProvider`。
7. ✅ 全量 Go 测试无回归（`go test ./...`）；原 byId 6/6、语义生态 7/7 无回归。

## 8b. byId 链服务端全面 Kotlin 化（2026-12-09）

用户锁定："不写 Java，全改成 Kotlin；我们等于是发命令给 Kotlin 让他操作"。据此把
byId 命令链的服务端实现从 Java 全量改写为 Kotlin。历史 `Remote*` 系列（另一套旧架构，
不在 byId 链上）本轮不动。

### 改写清单（Java → Kotlin，包名与 API 签名保持不变）

| 原 Java | Kotlin | 位置 |
|---|---|---|
| `ByIdCommandServer.java` | `ByIdCommandServer.kt` | `src/main/kotlin/dev/remotepsi/psi/` |
| `PsiHandleRegistry.java` | `PsiHandleRegistry.kt` | `src/main/kotlin/org/intellij/sdk/language/semantic/` |
| `PsiByIdService.java` | `PsiByIdService.kt` | 同上 |
| `RealPsiByIdExecutor.java` | `RealPsiByIdExecutor.kt` | 同上 |

### 关键决策：语义归属 Kotlin（撤回"搬到 Go"）

`resolveById` / `getReferencesById` **留在 Kotlin 侧**——树由 Kotlin 维护，
`PsiReference.resolve()` 是 IDEA 原生能力，Go 只发 id 命令、收 id 结果。这正是
"发命令给 Kotlin 让他操作树"的正确分工。此前 docs/16 的"语义全在 Go"是互斥的另一条
路线，本方案以 Kotlin 持有树 + Kotlin 执行语义为准。

### Java↔Kotlin 互操作（Java 测试/探针零改动）

- Kotlin `fun interface ReferenceProvider` → Java 方法引用 `SemanticUtil::referencesFor` 可用。
- Kotlin 显式函数 `registry()` / `boundRootId()` / `isReadLockObserved()`（而非 `val` 属性），
  保证 Java 侧看到的方法名与原 Java API 一致（属性会生成 `getXxx()`，破坏对拍）。
- `@JvmOverloads` 双构造器 + `@JvmStatic open/dispatch/encodeRequest` → Java 静态调用对齐。
- `operator fun get(id)` → Java 侧 `reg.get(id)`；`const val NULL_ID` → Java 静态字段。
- 编译链：`run_semantic_poc.sh` / `run_byid_cross.sh` 先 `kotlinc -jvm-target 21` 编 Kotlin，
  再 `javac` 编 Java 测试（classpath 含 Kotlin class + kotlin-stdlib），运行时亦挂 stdlib。

### 实测（Kotlin 版）

```
Kotlin 真实 executor 端到端（RealPsiByIdExecutorTest）：OK (5 tests), failures=0
  VALUE#4 -> PROPERTY#6 / children=5 / 15 句柄 / 引用回解 / 读锁已观察
Go→Kotlin 跨进程（run_byid_cross.sh）：3/3
  getParentById(4)->[6]  resolveById(4)->[6]  getChildrenById(0)->[1 6 11]
回归：PsiByIdHandleTest 6/6、SemanticEcosystemTest 7/7、go test ./... 全绿
```

## 8c. 阶段 0 编译验证闭环（2026-12-09，上次中断后补做）

用户锁定路线：**共享内存 + getById**（保留 shm 环，byId 逐步接管），阶段 0 =
验证 `Remote*` 那批 Java→Kotlin 迁移（上次编译验证被中断，结果未确认）。本轮补做并**全绿**：

- **编译层**：`build_main_kotlin.sh`（2026.2 SDK + JDK25，kotlinc 15 Kotlin + 28 Java
  双向符号解析 → javac 28 Java）通过，产出 **120 classes**，无错误，仅 3 条 deprecation
  警告（`FileTypeFactory` 已废弃 ×2、`RemoteLanguage` 构造器 deprecated ×1——与原 Java 行为一致）。
- **产物层**：10 个迁移类（RemoteBraceMatcher/DocumentationProvider/FileIconProvider/
  FileType/FileTypeFactory/FindUsagesProvider/Language/SemanticHighlightAnnotator/
  SyntaxHighlighterFactory/TokenTypes）class 全部产出；`plugin.xml` 注册的 15 个类逐一可在产物中定位。
- **跨语言引用层**：Java 测试/main 对 `RemoteLanguage.getInstance`、`new RemoteLanguage`
  等符号的调用全部解析（Kotlin 侧 `@JvmStatic` 生效）。
- **语义对拍层**：4 个新迁移类（Language/DocumentationProvider/FindUsagesProvider/
  SemanticHighlightAnnotator）与原 Java 版逐方法对拍等价（`engineId` 单例表、`keyOf`/ROLE
  常量、nullable 签名、静态工具方法均一致）。
- **运行时实例化层**：`javap` 确认 plugin.xml 里 7 个 Kotlin 扩展点类均有 public 无参构造器
  （反射实例化前提）；`RemoteFileType`(private+INSTANCE)/`RemoteLanguage`(有参+getInstance)/
  `RemoteTokenTypes`(object) 三者无 public 无参构造是**原 Java 即如此、且不在 plugin.xml**，非回归。

结论：阶段 0 通过，`Remote*` Kotlin 化无悬空引用、无行为漂移，可作为阶段 1（建树链路进 main）的稳定基线。

## 9. 剩余工程项 —— 已全部完成（2026-12-08）

> 本节原为待办清单，现已逐项落地并实测。分支 `research/pk-builder-native-ast`。

1. ✅ **id 与 Snapshot `NodeRecord.NodeID` 显式绑定**。
   统一口径：byId 协议的**对外 id = Snapshot nodeId**（Go emitter 的 FNV-1a 稳定 id）。
   nodeId 是稀疏 64 位哈希，不能做数组下标——**不改内部 O(1) 邻接缓存**
   （`PsiHandleRegistry` 仍用 AST 前序 index），在 `RealPsiByIdExecutor` 协议边界做
   `nodeId ↔ index` 的 O(1) 转换：生产路径传 `SnapshotReader`（`externalIds[i]=reader.nodeAt(i).nodeId()`，
   前序同构，节点数不符则安全降级为 index 恒等）；无 Snapshot 的测试路径恒等，旧测试零改动。
   `ByidTreeService.bind/rebind` 增可选 reader，`NativeAstBuilder.buildFromSnapshot` 透传。
   实证：硬切探针断言根节点与子节点 id 均为 Snapshot 节点表里真实存在的 nodeId。

2. ~~语义搬到 Go~~ **已确认撤回（2026-12-09）**：树由 Kotlin 维护，
   `resolveById`/`getReferencesById` 走 Kotlin 的 `PsiReference` 是正确的归属。

3. ✅ **`RealPsiByIdExecutor` 提升到 main**。已在 `src/main/kotlin/.../RealPsiByIdExecutor.kt`，
   由 `ByidTreeService`（applicationService）持有，接 IDEA 应用生命周期。

4. ✅ **跨进程换真实树 executor**。新增 `ByIdServerService`（applicationService）在 IDEA 进程内
   `ByIdCommandServer.open(arena, realExecutor).start()`，取代独立 JVM 的假表探针；
   `ByIdServerStartup`（postStartupActivity）按系统属性 `rpsi.byid.arena`/`rpsi.byid.document`
   自动启动（未配置零副作用）。新增 Go 探针 `cmd/byidrealprobe` 从 Snapshot 读真实 nodeId
   发命令，`ByidCrossProcessTest` + `run_byid_cross_real.sh` 验证返回结构与 Snapshot 一致
   （RESULT 6/6）。

5. ✅ **批量命令**。op=`BATCH`=12，一帧带多条子命令（子帧复用单帧编解码，长度前缀封装），
   摊薄跨进程往返。Go `EncodeByIdBatch`/`DecodeByIdBatch`/`ByIdClient.CallBatch` 与
   Kotlin `ByIdCommandServer.dispatch` 的 `dispatchBatch`（递归复用单命令分派）双向对齐。
   实测批量结果与逐条单命令一致。

6. ✅ **完整 PSI 方法集 byId 版**。byId 协议 op 1–11（导航/结构）+ 12（批量）+ 13/14（标量
   `getTextRangeById`/`getElementTypeIdById`）已覆盖全部可用纯整数表达的 PSI 方法。
   修复 `FIND_CHILDREN_OF_TYPE_BY_ID`=8 在 `dispatch` 漏处理（原落到 else 报 status=1），
   硬切后按数字 typeId 过滤 `TYPE_<id>` elementType。
   **归属边界**：`rename`/`findUsages`/`completion`/`diagnose`/`semanticTokens`/`goto`
   是语义操作，走 `SemanticRpcClient`（用 Snapshot nodeId 定位）——本身即 byId 版；
   `getText`/`getName` 等字符串由 Go 本地 Snapshot 读取，**不进纯整数环**（架构约束）。

**回归实测**：Go `go test ./...` 全绿；byId 链 16/16（`run_byid_verify.sh`）；
硬切生产路径 2/2（`run_hardcut.sh`）；跨进程真实树 6/6（`run_byid_cross_real.sh`）；
语义生态 7/7（`run_semantic_poc.sh`）。

## 10. isReferenceToById 边界 bug 修复（2026-12-11）

发现并修复真实 bug：`IS_REFERENCE_TO_BY_ID`(11) 原在 `dispatch` 内联 `resolveById(a)==b`，
当 `a` 为无效 id（或非引用元素，resolve 返回 NULL_ID=-1）且 `b=-1` 时，`-1==-1` 误判为 true。
修复分三层保持一致：`ByIdExecutor.isReferenceToById` 默认实现同时守卫输入 id、targetId 与
resolve 结果；`PsiByIdService.isReferenceToById` 同步修正根本逻辑；`RealPsiByIdExecutor`
覆盖并在 nodeId 空间守卫。`dispatch` op11 改为委托 `executor.isReferenceToById`。
回归测试 `testIsReferenceToNullIdGuard` 覆盖三种边界（NULL+NULL、非引用+NULL、ref+错 target）。

## 11. 导航效率实测：与原生 PSI 直调对比（2026-12-11）

`ByIdBenchmarkTest` + `run_byid_bench.sh`：同一棵真实 PSI 树（15 节点），
取父节点各路径跑 300000 次、3 轮取中位数（IDEA 2026.2 + JDK25，ns/op）：

| 路径 | ns/op | 相对原生直调 |
|---|---|---|
| ① 原生 `PsiElement.getParent()` | 161.0 | 1.00×（基线） |
| ② 原生 + IDEA 读锁 | 227.6 | 1.41×（读锁 +66.6ns） |
| ③ `PsiByIdService.getParentById(index)` 纯数组读 | **5.1** | **0.032×（快 31×）** |
| ④ `RealPsiByIdExecutor.getParentById(nodeId)` | 720.6 | 4.48× |
| ⑤ `ByIdCommandServer.dispatch(帧)`（不含 IPC） | 786.1 | 4.88× |
| ⑥ `ASTNode.getTreeParent()` 底层基线 | 7.5 | 0.047× |

**结论修正**（推翻上一轮"导航常数偏高"的定性判断）：核心 O(1) 邻接缓存（③）
**比原生 PSI 直调快约 31 倍**——预建数组读完胜原生 `getParent()` 的虚调用链。
真正慢的是 ④/⑤ 的**包装层**：每帧两次 `runReadAction` 读锁（②已证 +66.6ns）
与 nodeId↔index 的 HashMap 转换，叠加后达 720–786ns/op（约原生 4.5×）。

**已实施优化：批量读锁外提（2026-12-11）**。`ByIdExecutor.runBatch(body)` 默认直接执行
（假表不受影响），`RealPsiByIdExecutor` 覆盖为一次 `runReadAction` 包住整批；batchDepth
ThreadLocal 让内部 `read()` 在批量上下文跳过内层锁，`dispatchBatch` 整批走 `runBatch`。
优化后基准新增第 7 行：

| 路径 | ns/op | 相对单帧 |
|---|---|---|
| ⑤ `dispatch(frame)` 单帧 | 783.9 | 1.00× |
| ⑦ `dispatch(batch n-in-1)` 15 子命令一帧 | **203.5** | **0.26×（快 3.85×）** |

单命令路径不变（无批量上下文）；批量路径把 N 次读锁+编解码摊薄为 1 次。
同时消除了 `isReferenceToById`→`resolveById` 的嵌套读锁。
**仍存短板**：`getReferencesById`（全树 O(n) 扫描，无索引，原生 FindUsages 近似 O(命中)）；
单命令 executor 路径因每次 ThreadLocal 查找 + 读锁仍约原生 4.5×。

## 12. Go 侧本地结构投影（2026-12-08）：结构查询下沉，零 IPC

**问题**：用户指出"拉平写法性能有点低，要不 Go 也维护一棵树"。定位后发现瓶颈
**不在 Java 侧数组访问**（§11 已证纯数组读 5.1ns），而在 `ByIdClient.Call` 每次跨进程
往返：写请求环 → 对方处理 → 轮询响应环 + `time.Sleep(50µs)` 退避，实测 **1.92ms/op**。

**关键澄清：不需要"影子树"**。Go 侧本来就持有整棵树——`Snapshot.NodeRecord` 已编码
`parent/firstChild/nextSibling` 紧凑下标，而 Snapshot 正是 Go parser 生成并发布的。
缺的只是给这份已有字节加一层本地导航视图，无需写共享内存、无需与 Kotlin 双写。

**实现**：`runtime-go/semantic/local_tree.go` 的 `LocalTreeView`：
- 一次 O(n) 解码建 `nodeId→index` 哈希 + 推导 `lastChild/prevSibling`；
- 结构查询（parent/children/first/last/next/prev/type/range）全部 O(1) 本地数组读；
- 视图绑定 `SnapshotID`，换代整体替换引用，绝不并存双写；
- **归属边界不变**：语义查询（resolve/references/isReferenceTo）仍跨进程走 Kotlin，
  因为 `PsiReference` 绑定只存在于 Kotlin 真实 PSI 树。

`local_tree_bench_test.go` 基准（100000 次，AMD EPYC，ns/op）：

| 路径 | ns/op | allocs/op | 相对 |
|---|---|---|---|
| `LocalTreeView.Parent(nodeId)` 本地投影 | **6.1** | 0 | 1× |
| `LocalTreeView.Children(nodeId)` 本地投影 | **4.0** | 0 | 0.66× |
| `ByIdClient.CallParent` 跨进程往返 | **1,917,528** | 10 | **≈314,000×** |

`TestLocalViewMatchesByIdClient` 断言本地投影与跨进程 executor 返回**同一结果**
（同一份 Snapshot 数据），即结构查询可安全从跨进程下沉到本地。

**结论**：结构类 op（op 1–8、13–14、33–46、49–53 等纯树遍历）本地化后可消除约 5 个
数量级的延迟；跨进程只保留少数依赖 Kotlin 语义绑定的 op。本轮为**最小验证**（parent/
children/sibling/type/range），全面铺开（接入 `ByIdClient` 本地短路 + KV 缓存失效）待决策。

## 13. 全面铺开：ByIdClient 本地短路 + op 分流账本（2026-12-08）

用户确认"全面铺开"后，把结构投影接入 `ByIdClient`，按 op 自动分流。
逐方法审计 `PsiByIdService.kt`（408 行）的全部 53 个 op，账本见 `docs/21-byId-op分流账本.md`：

- **37 个本地可答**：答案完全由不可变 Snapshot 决定，走 `LocalTreeView.localCall` 零 IPC；
- **15 个必须跨进程**：依赖 `PsiReference` 绑定或 IDEA 环境状态（resolve/references/
  isReferenceTo/findReferenceAt/首个引用属性、navigationElement/originalElement/
  isEquivalentTo/isPhysical/isWritable、nextCodeLeaf/nextVisibleLeaf），Snapshot 无此信息；
- **OpBatch(12)**：传输层，子命令逐条再分流（本地直接答，仅不可本地的打包跨进程）。

**换代失效**：`ByIdClient.local` 是 `atomic.Pointer[LocalTreeView]`；`BindLocalTree(newView)`
整体替换引用，旧视图随即失效，`TestLocalTreeGenerationInvalidation` 覆盖绑定/换代/解绑。

**端到端基准**（走公开 `ByIdClient.Call`，50000 次，AMD EPYC）：

| 路径 | ns/op | allocs/op | 相对 |
|---|---|---|---|
| `client.Call(OpGetParentById)` 本地短路 | **38.96** | 2 | 1× |
| `client.Call(OpGetParentById)` 跨进程 | **1,864,388** | 12 | **≈47,850×** |

**一致性保障**：`TestLocalShortcutMatchesCrossProcess` 对全部 39 个可本地 op case
逐一比对「本地短路 client」与「纯跨进程 client」的结果，全部一致（含帧编解码路径）。
本地实现与 Kotlin 语义的对齐靠逐方法对照 `PsiByIdService.kt`（见 docs/21 账本逐条出处）。

## 14. Go 侧物化为对象树（2026-12-08，用户："直接搞成 go 对象，里面有结构"）

用户指出"拉平写法性能低"，要求把 Go 侧本地树从「扁平数组 + nodeId→index 映射 +
查询时现算」改成**真正的 Go 对象树**：每个节点是 `*LocalNode`，结构关系用指针直接表达。

**改造**（`local_tree.go` / `local_ops.go`）：
- `LocalNode` 物化 `NodeRecord` 全部标量，并持有 `parent/firstChild/lastChild/
  nextSibling/prevSibling/children` 指针；构造时 O(n) 连指针、推导 `lastChild/prevSibling`。
- 对象级导航 API：`Node(id)→*LocalNode`、`Root()`，以及 `Parent()/Children()/
  IsAncestorOf()/DepthFrom()/CommonAncestorWith()/DeepestFirst()/Text()/TextRange()`
  等访问器，全部 **nil 安全**（链式 `node.Parent().Parent()` 不 panic）。
- 语言服务可直接操作对象树，不再"发 id → 查 map → 读数组"；`local_ops.go` 所有
  本地 op 底层实现改写为走对象指针。
- **byId 兼容门面签名不变**：`Parent(id)/Children(id)/...` 内部委托对象树，
  `ByIdClient` 分流与 39 case 一致性测试完全不用改。

**基准**（AMD EPYC，ns/op，零 alloc）：

| 路径 | ns/op | 说明 |
|---|---|---|
| `ptr.Parent().ID()` 纯对象指针导航 | **0.89** | 语言服务持有 `*LocalNode` 的真实用法，无 map 查找 |
| `view.Parent(id)` byId 门面 | 5.3 | 每次 id→node 哈希查找（兼容路径） |
| `client.Call` 本地短路 | 35 | 含帧编解码 |
| `client.Call` 跨进程 | ~1,900,000 | 语义 op 才付此代价 |

纯指针导航比门面快约 6×：**对象树把结构查询从"哈希查表"降为"结构体字段读取"**。
这是"Go 侧维护一棵带结构的对象树"的核心收益，且结构查询仍零 IPC、语义 op 仍跨进程。

**修复**：构造对象树时发现 `prevSibling` 赋值方向写反（`prev.prevSibling=c` 应为
`c.prevSibling=prev`），已修正；`TestLocalTreeViewCorrectness` 捕获并回归通过。

**测试**：新增 `local_node_test.go`（`TestLocalNodeObjectTree` / `TestLocalNodeNilSafety`）
验证对象指针与门面结果一致、nil 安全；全量 Go 测试 + vet 全绿。

## 15. 语义查询本地化 + 写操作 RPC/换代（2026-12-08）

用户："语义查询改成 Go 结构体加 referenceById / 直接给 referenceId + 全局 getReferenceById；写操作改成 RPC + 换代。"三项决策均按推荐方案落地。

**① 对象树接入符号表**：
- `LocalTreeView.BindSymbols(Table)` 绑定这份 Snapshot 的 Go 权威符号表（来自 `tree.Parse` → `Build`，nodeId 与 Snapshot 同源，已核对生产链路一致）。
- `LocalNode` 新增 `ReferenceID()`（引用→定义）、`ReferenceIDs()`（定义→引用列表）、`IsReferenceTo()`；view 新增全局 `getReferenceById/getReferencesById`。底层是 `Table.Resolve/FindUsages`。
- 数据来源复用 Go 符号表，**不改 Snapshot ABI**。初版曾按名字解析（`defsByName[name][0]`），已在 §16 升级为词法作用域精确绑定。

**② 语义 op 本地短路 + Kotlin fallback**：
- 新增 `SemanticCapable(op)`（op 9/10/11/16），与 `LocalCapable` 分离——`LocalCapable` 语义不变，`TestSemanticOpsStillCrossProcess` 仍通过。
- `ByIdClient.Call/CallBatch`：结构 op 恒本地；语义 op 仅在 `view.HasSymbols()` 时走 `localSemanticCall`，否则**回退跨进程问 Kotlin**（保留对照与兼容）。
- 基准：本地 resolve 全局 13.96ns / 对象级 9.48ns（零 IPC）vs 跨进程 ~1.9ms。

**③ 写操作 RPC + 换代**（`write_rpc.go`）：
- `WriteRpcClient` 契约（`Rename`/`ApplyEdits`）与 byId 读环**完全分离**——字符串/编辑不进纯整数协议。
- `LocalWriteRpcClient` 用符号表产出 TextEdit（定义+引用），NOOP 实现保证零阻塞占位。
- `SnapshotRenewer.Install/ApplyWrite` 把 View/Table/ProjectIndex 作为一代整体原子替换（`atomic.Pointer`），陈旧 `SnapshotID` 写请求被拒，杜绝"新树+旧符号"撕裂。

**测试**：新增 `semantic_local_test.go`（对象级引用导航 / 语义本地短路 == 跨进程 / 未绑回退 / 写换代与陈旧拒绝）；全量 Go 测试 + vet 全绿。docs/21 账本同步标注 4 个语义 op 可本地。

## 16. 引用绑定：从"按名字"改为词法作用域精确边（2026-12-08）

用户："肯定不能按照名字来啊。"——否定初版 `semantic.Build` 的按名字解析。

**问题**：初版 `Table` 用 `defsByName[name]` / `refsByName[name]` 全局索引，`Resolve(ref)` 取
`defsByName[name][0]`。两个函数各有参数 `a` 时，各自的 `return a` 都被绑到第一个 `a`；
`FindUsages`/`Rename` 同样按名字反查，会误改同名但不同作用域的引用。这是实质错误的语义，
不是性能问题。

**改造**（`semantic/symbol.go`，ABI 不动——引用边属语义归 Go 符号表，Kotlin 只维护树）：
- 玩具语言 AST 作用域链完整：`Identifier → Return → Block → Function → ParamList → Param`。
- `Build` 两遍：① 识别定义(Function/Param)/引用(Identifier) 并定位名称 UTF-16 区间；
  ② 对每个引用沿 parent 链找**所属 Function**，候选集限定在该函数的 Param 作用域内按名匹配，
  未命中回退到同名函数名，仍无匹配视为未解析。
- 结果**一次性物化为精确边**：`refToDef[refID]=defID` + `defToRefs[defID]=[]refID`。
- `Resolve`/`FindUsages`/`Rename` 全部改查物化边，运行时零按名字匹配；`Resolve` 仍 O(1)。

**测试**（`symbol_precise_test.go`，只增不改）：
- `TestResolveScopedNotByName`：`func foo(a){return a;} func bar(a){return a;}` 两处 `a`
  分别绑到各自函数的参数，FindUsages 互不串——按名字实现必然失败。
- `TestRenameScopedNotByName`：rename foo 的 a 只产出 2 个 edit（foo 定义+foo 引用），
  bar 段原封不动。
- `TestResolveUnresolvedAndFunctionFallback`：未定义名 → 0；`return foo` → 绑到函数自身。
- 全量 Go 测试 + vet 全绿；docs/21 账本同步纠正"按名字"措辞。

**边界仍在**：玩具语言按作用域解析，与真实 IDEA `PsiReference.resolve` 的重载/泛型/闭包
等精度仍有差距；接真实 PSI 时这 4 个 op 应改回 Kotlin 精确绑定（不绑定符号表即自动回退跨进程）。

## 17. 跨文档投影索引：精确优先、按名兜底（2026-12-09）

延续 §16——"不能按名字"同样适用于跨文档场景。`ProjectIndex.Resolve/FindUsages`
初版仍是按 `name` 全局匹配：本文档已精确解析的引用（如 `return a` 绑到本函数参数）
会被别文档同名定义覆盖；FindUsages 会串入已绑定到他处的同名引用。

**改造**（`semantic/project.go`）：
- `rebuild` 除 name 倒排 + (docId,nodeId) 身份表外，新增 `unresolvedByName`——
  只收录本文档 Table 无精确边的引用（词法作用域无法解析、需跨文档兜底的，如 `return add`）。
- `Resolve(doc,node)`：① 查该文档 Table 精确边 `refToDef`，命中即返回本文档定义，
  绝不被跨文档同名定义覆盖；② 仅未解析时按名字跨文档找同名定义兜底。
- `FindUsages(doc,node)`：只返回 `unresolvedByName[name]`——即名字匹配且未精确绑定到
  他处的引用；已精确绑定的同名引用被排除。

**测试**（`project_precise_test.go`，只增不改）：本地精确边优先于跨文档同名 /
FindUsages 排除已绑定他处的同名引用 / 未解析引用仍按名兜底（保护原有跨文档能力）/
parser parity 防线。全量 Go 测试 + vet 全绿。

## 18. 两个移植语言接入本地对象树链路（2026-12-09）

用户："先接入你移植的2个语言吧。"——把 Go 移植的 **Simple Language** 与 **tsgo token 树**
也接入前面建好的「Snapshot → LocalTreeView 对象树 → 结构 op 零 IPC」链路。

**分层**（保持依赖干净，语言包不反向依赖 semantic）：
- 每个语言包导出纯函数 `BuildSnapshotBytes(src, sid, did, ver) → Snapshot 字节`：
  - `simplelang/snapshot.go`（新）：把 Go 移植版 PSI 树前序扁平化 + **结构路径 FNV-1a 稳定
    nodeId** + ElementType→语言内 typeId 映射 + UTF-16 区间（ExplicitUTF16 直传）。languageId=3。
  - `tsgo/snapshot_view.go`（新）：复用现有 `ParseTokens → tsToLogical → toSnapshotNodes →
    snapshot.Build`，纯内存编码，不碰 `OpenDocument` 的落盘/LSP 行为。languageId=2。
- semantic 层只吃 Snapshot 字节：`NewLocalTreeView(data)` 建对象树，结构 op 自动本地短路。
- **不动 parser.go / lexer.go / service.go 任何现有行为**——IDEA parity、tsgo 端到端测试零回归。

**接入范围 = 结构层**（用户确认）：nodeId / typeId / 父子兄弟 / UTF-16 区间 / name。
语义（resolve/references）本轮不接：tsgo 真实语义仍走 LSP，simplelang 属性引用留待后续。
符号表（§15-17）仍是玩具语言专用，未绑定即自动回退跨进程——机制不变。

**测试**（`language_bridge_test.go`，外部测试包，只增不改）：
- `TestLanguageSnapshotBuildsLocalTreeView`：两语言能建对象树，指针遍历覆盖全部节点，
  每个节点沿 parent 链回到根。
- `TestLanguageNodeIDStable`：同源码跨 snapshotId 重解析，nodeId/typeId/区间不变。
- `TestLanguageStructOpsLocalShortcut`：过 `ByIdClient.Call` 的 getParent/getChildren/
  elementType 走本地短路（不起 server，超时即判失败），结果与对象树直读一致。
- 全量 Go 测试 + vet 全绿；docs/03 补 languageId=3 分配。

## 19. 第三门移植语言 TOML 接入本地对象树链路（2026-12-09）

用户："你不是还移植了一门语言吗。"——补接漏掉的第三门移植语言 **TOML**
（`docs/13`：IDEA 2026.2 bundled 插件 `org.toml.lang` 词法+语法 Go 移植，
全语法穷举逐字节 parity 100%），languageId=4。

**接入方式**（与 §18 的 simplelang/tsgo 完全同构，结构层）：
- 新增 `toml/snapshot.go`：把 `toml.Parse` 的 `*ParseTree` 前序扁平化 + **结构路径
  FNV-1a 稳定 nodeId** + ElementType→语言内 typeId 映射（复合节点/token/标点分号，
  双关 token `BARE_KEY_OR_*`、空串 DOT 各占独立 id）+ UTF-16 区间显式直传。
- 语义不接：TOML 是声明式配置语言、无 `PsiReference`，忠实官方语义。
- **不动 parser.go / lexer.go**：IDEA parity 与 `toml` 包全部现有测试零回归。

**测试**（`toml_bridge_test.go`，独立新文件，只增不改，复用 §18 的 `langCase`/`allNodes`）：
建树 + 每节点沿 parent 回根 / 跨 snapshotId 的 nodeId 稳定 / 结构 op 经 `ByIdClient`
本地短路零 IPC 且 == 对象树直读 / Snapshot Header 的 languageId==4。
全量 Go 测试 + vet 全绿；docs/03 补 languageId=4 分配。

**至此三门移植语言（simplelang / tsgo / toml）全部接入**「Snapshot → LocalTreeView
对象树 → 结构 op 零 IPC」链路；语义 op 未绑定符号表时一律回退跨进程 Kotlin，机制不变。

## 20. tsgo 引用跳转正式回归测试（2026-12-09）

用户："Tsgo 呢能测试出来引用跳转这些吗" → "可以，第一个吧"（把 tsgo 跳转/引用做成可重复跑的正式回归测试）。

**背景**：tsgo 语义能力此前只有 demo main（`engine_test_main.go`，靠打印 `[OK]` 人工判定）与
`verify_inprocess.sh` 探针，证明"语义可算"但没有硬断言、退出码不代表结果，不能进 CI。
实测确认能力存在：Definition（调用点 `add(1,2)` → 声明 @9）、References（4 处）、
Rename（4 edits）、Diagnose（TS2322/2304/1003）、Complete（52）、SemanticTokens（12）。

**本轮**：新增 `engine_semantic_test.go`（build tag `tsgo_inproc`，`testing.T` 硬断言）：
- `TestTsgoSemanticDefinitionAndReferences`：跳转目标 offset 精确落在函数声明的 `add`
  `[9,12)`、nodeId 非零且重复解析稳定；`wrong` 的引用恰为 4 处、各 offset 合法且含声明点。
- `TestTsgoSemanticDiagnoseRenameTokens`：三类诊断 code（纯数字 2322/2304/1003）、
  rename 4 edits 且 replacement 一致、语义高亮含 `add` 声明 token。
- `TestTsgoSemanticStaleVersionRejection`：过期版本被拒。
- 修一个测试假设错误：诊断 code 是纯数字（`codeOf` 用 strconv），demo 的 `TS` 是显示前缀。

**驱动**：新增 `run_semantic_regression.sh`（不改原 demo 脚本）——自动确保 fork + Go 1.26、
拷引擎/helpers/测试进 `typescript-go/internal/rpsi/`、带 `-tags tsgo_inproc` 跑 `go test`，
**退出码即结果**（pass=0），可直接接 CI。实测 3 测试全过、`PASS`、退出码 0。

**边界**：测试跑在 fork module 树内（internal 包可见性约束），主仓库 `go test ./...` 因 build
tag 隔离不受影响、全绿 + vet 干净。语义 nodeId 仍是 inproc 的 `stableNodeID(uri,off)`
（另一套派生），仅验证引擎语义正确性；生产 LSP 路径用 `NodeIDAtOffset` 映射回 token 树/Snapshot
同源 id（见 §19 前 tsgo 分析），两者不混用。

## 21. tsgo 语义能力补齐：hover + 签名/符号/折叠/类型定义（2026-12-09）

用户："常用的 PSI 功能都在 tsgo 测了吗——导航/重命名/悬停引用/跳转定义/高亮等等"，
并明确"直接调用 lsp 方法、不要跨进程"。经两轮确认，最终决策：**只加 inproc 测试能力，
不碰生产跨进程路径**。

**能力盘点**（此前测试 vs tsgo 底层）：
- 已测：Definition / References / Rename / SemanticTokens / Diagnose / Complete / 版本校验。
- 缺：Hover（引擎未实现）、签名帮助 / 类型定义 / 文档符号 / 折叠（底层 `internal/ls` 支持但契约未暴露）。
- 底层还支持实现跳转/格式化/inlay hints，但参数复杂（CrossProjectOrchestrator 等）、断言模糊，本轮不加。

**本轮**（全部在 inproc 侧，build tag `tsgo_inproc`，fork module 内 go test）：
- `engine.go` + `helpers.go`：新增 `Hover`（quickInfo，hoverText 从 union 提文本）、
  `SignatureHelp`、`TypeDefinition`、`DocumentSymbols`、`FoldingRanges` 五个契约方法 + 对应 Out 结构。
- `engine_semantic_test.go`：6 个硬断言测试全过——跳转目标 offset 精确、引用数量与位置、
  rename edits、三类诊断、高亮 token、**hover 文本含符号名**、补全候选、
  **签名 label 含类型**、**文档符号含 add/wrong**、**折叠区间合法**、
  **类型定义 f:Foo 跳到 interface Foo**、过期版本拒绝。
- 探针过程中修一个假设错误：诊断 code 是纯数字（codeOf 用 strconv），非 `TS` 前缀。
- 驱动仍为 `run_semantic_regression.sh`（go test + 退出码即结果，可接 CI）。

**架构边界（重要，本轮明确记录）**：
- 进程内直调 `internal/*` 只能在 `github.com/microsoft/typescript-go` module 树内编译
  （Go internal 可见性硬约束），主仓库 `service.go` **永远不能**直接调——这是当初走
  `tsc --lsp --stdio` 子进程的根本原因，非疏漏。
- 用户曾选"生产切直调"，但经说明其代价（长期依赖 115 万行 fork + Go 1.26 toolchain、
  需把 server 搬进 fork 树编译、OpenDocument 补 Snapshot 发布、IDEA 换连新 server），
  最终回退为"只加测试能力、保留跨进程现状"。
- 因此本轮**未改** `service.go` / `cmd/tsgoserver`（曾加的跨进程 Hover 已撤销）。
  inproc 语义引擎是能力验证与回归测试载体，不是生产 server。

## 22. tsgo 语义能力补齐：实现跳转 + 格式化 + inlay hints（2026-12-09）

用户："可以，跳转/格式化/inlay hints 你都做吧"。承接 §21「底层支持但本轮不加」的三项，
全部在 inproc 侧补齐（build tag `tsgo_inproc`，fork module 内 go test），**不碰生产跨进程**。

**本轮改动**（`runtime-go/tsgo/inproc/`）：
- `engine.go`：新增三个契约方法 + 对应 Out 结构——
  - `Format`：`ProvideFormatDocument(uri, FormattingOptions{TabSize:4,InsertSpaces:true})`，
    复用 `TextEditOut`，编辑按 offset 降序返回（便于从后往前应用）。
  - `Implementation`：`ProvideImplementations(params, orchestrator=nil)`——
    `handleCrossProject` 在 orchestrator==nil 时走单项目路径，无需构造 CrossProjectOrchestrator。
    复用 `extractLocations`（ImplementationResponse 与 Definition 同为 union 别名）。
  - `InlayHints`：`ProvideInlayHint(全文 range)`；因 fork 默认 inlay 偏好全关
    （`isAnyInlayHintEnabled` 直接返回空），在 `NewEngine` 里 `session.Configure(prefs)`
    显式开启参数名/变量类型/函数返回类型三类偏好。
- `helpers.go`：新增 `inlayLabelText`，从 `StringOrInlayHintLabelParts` 联合类型提纯文本
  （string 优先，否则拼 `InlayHintLabelPart.Value`）。
- `InlayHintOut.Kind` 对齐 LSP：`1=类型`（如 `: number`）、`2=参数名`（如 `a:`）。
- `engine_semantic_test.go`：3 个硬断言测试——
  - `TestTsgoSemanticImplementation`：接口方法 foo → 精确跳到 class C 的 foo 实现。
  - `TestTsgoSemanticFormat`：裸函数体应用编辑后出现 `function f() {` 与 4 空格缩进 return。
  - `TestTsgoSemanticInlayHints`：参数名提示 a:/b:（kind=2）+ 类型提示 `: number`（kind=1）。
- 探针阶段先验证真实输出形态再写断言（避免臆测 kind 方向：初把 1/2 写反，按探针结果修正）。

**回归结果**：`run_semantic_regression.sh` 9 个 `TestTsgoSemantic*` 硬断言测试全过
（Definition/References、Diagnose/Rename/Tokens、Hover/Complete、签名/符号/折叠、
TypeDefinition、版本拒绝、Implementation、Format、InlayHints），退出码 0。
生产 `service.go` / `cmd/tsgoserver` 仍未改动。

## 23. 优化：Kotlin getReferencesById 从 O(n) 全树扫描 → 懒建引用倒排索引（2026-12-09）

用户："你选择优化吧"。盘点六个候选短板后，选**收益/风险最优**的一项：
§20 点名 `getReferencesById` 是全树 O(n×refs) 扫描（对每个元素调 `ref.resolve()`），
而 Go 侧 `Table.FindUsages` 早已是 `defToRefs` 倒排索引 O(命中)——两边不对称。

**为何安全**（关键前提，来自 §18/§19 不可变绑定语义）：
- `ByidTreeService.bind/rebind` 每次换代 `new RealPsiByIdExecutor(file, reader)`，
  executor 与 `reg`/`svc` 是同一 Snapshot 世代的整体；换代时旧对象连同索引一起丢弃。
- 因此索引是**世代内不可变**的：懒建一次后永不过期，无需显式失效，也不与写换代冲突。

**实现**（`PsiByIdService.kt`）：
- 新增 `RefIndex(defToRefIds: IdentityHashMap<PsiElement, LongArray>)`，
  `@Volatile` + `synchronized` 双重检查懒建（IDEA 读锁允许多线程并发读）。
- 构建逻辑与 `getReferencesByIdScan` 逐字对齐：遍历 allElements → `refsOf(e)` → `ref.resolve()`，
  用 PsiElement **身份**分组；两处等价细节：① 每个元素对同一 target 只计一次
  （scan 版命中即 `break`，用 per-e `IdentityHashMap` 集合去重）；② `target===e` 自引用跳过。
- `getReferencesById(id)` 改为 O(命中) 读索引；保留 `getReferencesByIdScan(id)` 原实现
  供对拍与基准，**生产 dispatch 仍走索引版**（op10 分派不变）。
- `resolveById` / `isReferenceToById` 未动（本来 O(refs)，改它有语义/读锁风险，收益低）。

**验证**（`run_refindex_verify.sh`，IDEA 2026.2 + JUnit，退出码即结果）：
- `RefIndexEquivalenceTest` 4 个测试全过：对每个 id 对拍索引版 vs 扫描版（数量+顺序一致）、
  NULL/越界 id 返回空、懒建幂等、**性能对照**。
- 性能：20 节点 Simple 树、2000 轮，索引版 7,527µs vs 扫描版 216,056µs = **28.7×**
  （节点越多收益越大，大文档接近 O(n)×倍数）。
- 回归：`run_byid_verify.sh` 16 测试全过（含 references/resolve 走索引版）、
  `run_psi_api_verify.sh` 对齐测试全过（唯一 FAILURES 是 `TestClassCodeOwnerResolverImpl`
  缺 jar 的既有 IDEA 报告期噪声，脚本已正确忽略）。

**未选的其他五项**（记录决策，避免重复评估）：① 消灭跨进程语义兜底——依赖给所有语言绑 Go
符号表，属架构层、正确性风险高；② Java 单帧 executor 720ns——读锁是 IDEA 硬约束，空间小；
③ 写 RPC + 换代——设计取舍，不动；④ Go 全量重解析——大工程，另立；⑤ tsgo LSP 调用
几十 ms——引擎固有，与本协议无关。

## 24. 优化：写路径 ApplyTextEdits 单次分配 + ASCII 快路径（2026-12-09）

用户："继续优化，写操作还有优化的空间吗"。回答：**有，且不碰架构边界**——
写操作本身（RPC + 换代）不动；优化的是每次写都要走的 `document.ApplyTextEdits`
（UTF-16 edit → UTF-8 新源码，rename 的典型规模是几十到上千处编辑）。

**定位**（`runtime-go/document/edit.go`）：两个 O(k×N) / O(N) 热点——
1. 拼接用 `out = src[:s] + repl + src[e:]` 从后往前逐条重建整串：k 处编辑复制 k 次全文，
   1000 处/74KB 文档 = **74MB 分配、1010 allocs**、10.86ms。
2. `buildLayout` 为转换 k 个边界建两张 O(utf16Len) 全表（`byteAtU16`/`validBoundary`），
   即使纯 ASCII（此时 byteAtU16[u]≡u、边界全合法）也照建不误。

**改动**：
- 拼接改为 `strings.Builder` 预 `Grow(精确新长度)`、按段拷贝一次成型 → O(N+总替换长)，
  同时校验负长度防溢出。`ByteToUtf16` 反查与 `byteOffset` 语义不变。
- `buildLayout` 在计数遍历时顺带检测 `asciiOnly`；纯 ASCII 直接返回轻量 layout（不建表），
  `byteOffset` / `ByteToUtf16` 增加 asciiOnly O(1) 分支。多字节/emoji 路径完全不变。
- 正确性：buildLayout 的 `decodeRuneAt` 沿用；asciiOnly 只对全部 `r<=0x7F && size==1` 成立，
  中文/emoji/混合一律走原路径。

**基准**（AMD EPYC，2000 行文档，ns/op）：

| 场景 | 优化前 | 优化后 | 加速 |
|---|---|---|---|
| 1000 处 rename 编辑 | 10.86ms / 74.4MB / 1010 alloc | 0.171ms / 107KB / 6 alloc | **63.5× / 分配 713×** |
| 单处编辑 | 322µs / 729KB / 6 alloc | 154µs / 74KB / 4 alloc | 2.1× / 分配 10× |

**测试**：新增 `TestApplyTextEditsAsciiFastPathBounds`（ASCII 快路径仍拒越界）、
`TestByteToUtf16RoundTrip`（ASCII/中文/emoji/混合 byte↔u16 往返）、
`BenchmarkApplyTextEditsSingle/Many`；原有 6 个边界测试（中文/emoji surrogate/重叠/撤销）
全过，`go test ./...` 全模块绿、`go vet ./document/` 干净。

**仍有但不选的优化**：`buildLayout` 剩余 154µs 是必需的一次 O(N) 扫描（验证越界必须知
utf16Len），再降需改协议传字节偏移——涉及 ABI，另立；真正的"语法感知增量重解析"
仍是大工程，与本次 edit 拼接优化正交。

## 25. Go 全量重解析的 Parse 侧优化（2026-12-09）

写路径 `CHANGE_DOCUMENT` = ApplyTextEdits（§24 已优化）+ 全量 `tree.Parse` + Snapshot
Build/Publish。`cmd/bench` 分解显示 Parse 占 70k 节点全流程约 70%（57ms / 81ms），
是本轮优化目标。pprof 定位分配热点：`lex` 55% + `addNode` 34%。

**改动**（`runtime-go/tree/nodeid.go`，NodeID 逐字节不变）：
- `stableID` 内联 FNV-1a（`hash/fnv.New64a` 的 interface 派发 + 对象分配 + `[]byte(path)`
  转换全消除）；已用 10 万随机样本比对内联实现与标准库输出 0 差异。
- `addNode`：路径构建改栈上 `[96]byte` + `strconv.AppendUint/AppendInt`（零中间 string），
  `ordinals` key 由拼接字符串改 `struct{parentID,typeID,name}`（省 2×FormatUint + 拼接 + 哈希）。
- `lex` 加 `skipWhitespace` 参数：Parse 本就过滤空白 token，直接在词法层跳过，省掉空白
  token 分配与二次过滤扫描；`out`/`nodes`/`ordinals` 全部按源码/token 规模预分配，消除 append 扩容。

**正确性守卫**：新增 `TestAbsoluteNodeIDsFrozen` 锁定 `func add(a,b){return a;}` 的 8 个
绝对 NodeID（含 file root 常量）——NodeID 是 Snapshot↔Kotlin PSI 树的绑定键（§9），
任何 FNV/路径漂移都会立即失败。原有 ID 稳定性/改名/UTF-8 测试全过。

**基准**（AMD EPYC，`BenchmarkParse`，1 万函数 / 7 万节点）：

| 指标 | 优化前 | 优化后 | 改善 |
|---|---|---|---|
| 时间 | 47.6ms | 13.8ms | **3.45×** |
| 分配量 | 81.9MB | 21.2MB | 3.87× |
| alloc 次数 | 251505 | 748 | **336×** |

端到端 `cmd/bench`（70k 节点）parse 57.4ms→21.3ms，parse 与 build 由 3:1 变为基本持平。

**仍有但不选**：`snapshot.Build` 的 `[]*NodeRecord` 每节点独立堆分配（可改值切片），
属另一处重构，端到端收益需重测，与本次 Parse 优化正交——记录为下一候选，不混入本轮。

## 26. snapshot.Build 分配优化（2026-12-09）

承接 §25 候选。Build 的产物经 PublishAtomic 落盘被 Kotlin mmap 直读，字节布局不可漂移。
pprof 显示分配热点：`&NodeRecord{}` 每节点一次 + `EncodeNode` 每节点一次 64B 中间切片。

**改动**（`runtime-go/snapshot/builder.go` + `protocol.go`，字节输出逐字节不变）：
- `records` 从 `[]*NodeRecord` 改值切片 `[]NodeRecord`：一次连续分配，消除每节点
  `&NodeRecord{}` 堆分配与指针追逐；父子/兄弟索引建立处 `records[i].Xxx=` 在值切片上
  同样可直接寻址，语义不变。
- 新增 `encodeNodeTo(buf, *NodeRecord)` 直接写最终 buf 的节点表区段，消除每节点
  64B 中间切片与一次 copy；保留 `EncodeNode` 对外 API（内部复用 encodeNodeTo）不改测试。

**正确性守卫**：新增 `TestBuildByteExactGuard` 锁定一个含中文 name/UTF-16 推导/兄弟链
用例的 Build 输出 SHA256（`183846f6...e31`，len=850）——跨进程读的字节布局契约，
任何漂移立即失败。原有协议往返/Build-Sanity/ProtocolV2 测试全过。

**基准**（AMD EPYC，`BenchmarkBuild`，1 万函数 / 5 万节点）：

| 指标 | 优化前 | 优化后 | 改善 |
|---|---|---|---|
| 时间 | 11.0ms | 9.19ms | 1.20× |
| 分配量 | 18.0MB | 14.4MB | 1.25× |
| alloc 次数 | 100849 | 848 | **119×** |

**仍有但不选**：pprof 显示 Build 剩余 CPU 热点是 `idToIndex`/`lastChild` 两个 map
（`mapaccess2_fast64` 26% + `mapassign_fast64` 21% + hash/evacuate）。把它们改成更紧凑
结构（数组直索引/预分配桶）是算法层改动，收益更大但需单独评估正确性——记录为下一候选。

## 27. 第四门移植语言 JSON 接入（2026-12-09）

用户："再移植一门语言呢，你判断选择。"——选定 **JSON**（IDEA 2026.2 bundled 插件
`com.intellij.modules.json`），延续「IDEA 官方 PSI → Go 移植 → 逐字节 parity → 接入本地
对象树」范式（详见 docs/22）。选它的依据：嵌套结构（OBJECT/ARRAY）+ 复合 PROPERTY，
与 TOML 的扁平结构互补，可验证对象树更深层投影；ground truth 经 javap 确认反射签名
与 TOML 模板一致、可达。

- Go 侧 `runtime-go/json/`（lexer/parser/snapshot）；20 用例与官方插件 dump 逐字节
  parity（`TestParityWithIDEA` 19/19 通过，token 100%），修正 5 个真实行为点（顶层 comment
  不包 error、缺 value/缺冒号的 PROPERTY 区间、冒号前空白归属、ARRAY 双逗号恢复）。
- `languageId=5`（docs/03 已补）；`semantic/json_bridge_test.go` 三项硬断言：对象树可建、
  nodeId 跨 snapshotId 稳定、结构 op 本地短路零 IPC 且 == 对象树直读。
- 范围 = 结构层，与 §18/§19 一致；语义（schema 跳转）不在本轮。

**至此四门移植语言（tsgo / simplelang / toml / json）接入**本地对象树链路。

### §28 Build 的 uint64-map 热点消除（idToIndex / lastChild）

§26 记录的下一候选：pprof 显示 `snapshot.Build` 剩余 CPU 集中在两个 map
（`mapaccess2_fast64` 30% + `mapassign_fast64` 5% + `memhash64`/`aeshashbody` 6% +
`evacuate_fast64` 3%，合占 ~48%）。本轮按 key 性质分别消除：

- **`lastChild`（key=parentIndex，紧凑下标 `[0,len(nodes))`）**：改 `[]uint64` 数组直索引，
  槽内存 `idx+1`（0 表示空，避开 index 0 哨兵冲突）。零 hash、零 evacuate。
- **`idToIndex`（key=稀疏 uint64 NodeID，FNV/路径哈希，无法直索引）**：改预分配桶的开放寻址
  表 `idIndex`（`builder.go`）：容量取 `>=2n` 的 2 的幂（负载因子 ≤0.5，探测链短），
  Fibonacci hashing（`key*golden >> shift`）一次乘法定位，独立 `used []bool` 标记空槽
  （不用 key 值做哨兵，兼容 key=0 与 MaxUint64）。消除 bucket 链指针追逐、evacuate、
  hash 的 interface 派发。

**逐字节守卫**：`TestBuildByteExactGuard`（SHA256）通过——两个 map 的改造不改变输出字节。

**补边界测试**（原 Go map 隐式保证、自定义结构需显式验证）：`snapshot/idindex_test.go`
新增 4 测试：`TestIDIndexEdgeKeys`（key=0/MaxUint64/重复拒绝/不存在查询）、
`TestIDIndexSparseStress`（4096 个真实 FNV 稀疏 ID put/get）、
`TestBuildSparseNodeIDs`（端到端稀疏大 ID 建树，解码校验父子/兄弟链）、
`TestBuildRejectsDuplicateAndUnknownParent`（保留原错误契约）。

**实测收益**（AMD EPYC，BenchmarkBuild，5 万节点）：

| 指标 | §26 后基线 | 本轮后 | 改善 |
|---|---|---|---|
| funcs=10000 | 8.89ms / 14.4MB / 856 alloc | **3.76ms / 11.9MB / 176 alloc** | **2.36×**，alloc **4.9×** |
| funcs=1000 | 1.05ms | 0.371ms | 2.82× |
| 端到端 70k 节点 build | ~19ms | 10.4ms | ~1.8× |

pprof 复查：`mapaccess2_fast64` / `mapassign_fast64` / `evacuate_fast64` 全部消失；
剩余 map 开销是 `nameOffset map[string]uint32`（string table 去重，`faststr`，不在本轮范围）。

全模块 `go test ./...` 绿、`go vet` 干净。**下一候选**：`nameOffset` 的 string map 与
`u16At` 全表清零（`memclrNoHeapPointers` 16%）——前者需权衡去重语义，后者是 O(源码字节)
必需表，均待单独评估。

### §29 第一门「结构 + 语义」完整语言：Simple Language

用户诉求：移植一门能**跳转 / 引用 / 高亮**的语言。三者本质是引用解析（定义/引用/精确边）。
选 **Simple Language**（languageId=3）：它是唯一有官方语义 ground truth 的候选
（`SemanticEcosystemTest` 6 测试覆盖 resolve/goto/findUsages/rename/annotator/folding；
`SemanticUtil.resolveValue` 规则明确），而 TOML/JSON 无引用语义、tsgo 属 inproc 另轨。

- Go 侧新增 `runtime-go/simplelang/semantic.go`：`BuildSymbols` 复用 `ToLogicalNodes` 的
  nodeId（与 Snapshot 同源），按官方语义「VALUE → 同文件同名 KEY 的 PROPERTY」在
  **Build 期物化精确边**（运行时零按名匹配），返回标准 `*semantic.Table`。
- `semantic/symbol.go` 新增公开构造 `NewTable(...)` 供外部语言注入符号；toy 的 `Build`
  路径零改动。
- **对拍**：`simplelang/semantic_test.go` 6 测试复刻 `SemanticEcosystemTest` 全部断言
  （bar→bar、foo→foo、qux→null、findUsages、rename、semanticTokens、nodeId 同源）全过；
  `semantic/simplelang_semantic_bridge_test.go` 经真实 `ByIdClient` 验证跳转/引用**零 IPC**。
- 三件套消费：跳转/引用走本地短路语义 op；高亮走既有 `semanticserver` 的
  `Table.SemanticTokens()` RPC（role 2/3 对齐 annotator）。生产跨进程代码未新增，
  IDE 侧 simplelang 原生 PSI 的 `PsiReferenceContributor` 路径不变。

详见 docs/23。至此 simplelang 从「结构层 parity」升级为「结构 + 语义」完整移植。

---

### §30 生产 Hover 装配：从静态壳到真实 LSP quickInfo（2026-12-09）

**诉求**：「主要就是想解决查引用/跳转/hover/hint，目前打平原生 Kotlin 实现了吗」→「Hover 肯定要改」。
澄清后确认三件事：① 数据源走 **tsgo LSP 真实 quickInfo**（非 Go 符号表的 kind/name）；
② **接进 IDE 生产路径**（非仅端到端验证）；③ **完整装配**（新启 runtime + 真实 rpc）。

**方向反转说明**：§21 曾因用户「不要在跨进程生产路径堆 Hover」撤销跨进程 Hover，
本次按新决策恢复——但走**正式生产能力**（后台预取 + 本地缓存 + 零 EDT 阻塞），
与 diagnose/complete/semanticTokens 同款，不是测试探针。

**发现的根因（比 hover 本身更根本）**：生产 IDE 路径 `RemoteFileViewProviderFactory`
一直 `bind(file, reader, SemanticRpcClient.NOOP)` —— 从没接过 runtime/rpc。
真实语义只在 `RealSemanticFeaturesTest`（反射手动 bind）和 `TsgoRpcTest`（三进程）里跑。
所以只加 "HOVER op + client 缓存 + DocumentationProvider 读缓存" 三件套在 IDE 里永远是空缓存。
必须先补生产语义装配。

**三层改动**：

1. **Go（生产 server）**：`runtime-go/tsgo/service.go` 新增 `Service.Hover(uri, offUtf16)`
   调 LSP `textDocument/hover`，`hoverTextFromLsp` 按 MarkupContent→string→MarkedString[]
   顺序提纯文本（对齐 inproc `hoverText`），区间映射 UTF-16；`cmd/tsgoserver/main.go`
   加 HOVER op + expectedVersion 前置校验 + response.hover 字段。
2. **Java 客户端**：`SemanticRpcClient` 加 `prefetchHover/hover` + `Hover` DTO（默认空）；
   `TcpSemanticRpcClient` 实现后台预取 + 按 (uri,offset) 缓存 + 换代丢弃。
3. **IDE 装配（新）**：`TsgoSemanticService`（applicationService，plugin.xml 注册）按系统属性
   `-Drpsi.tsgo.{tsc,out,server,root}` 懒启 tsgoserver + 真实 client；`autoBind` 在属性配置时
   注入真实 rpc 而非 NOOP，并 `ensureOpenAndPrefetch` 后台预取（诊断→tokens→按 token 起点逐个 hover，
   幂等按 documentId+uri+version）；`RemoteDocumentationProvider` 优先读 hover 缓存展示 quickInfo，
   无缓存/未装配降级到原 kind+name+snapshot 静态壳。未配置属性时全链路零副作用。

**验证（全部实测）**：
- `tsgo/service_hover_test.go`：contents 四种联合类型 7/7；
- `TsgoHoverTest`（端到端 Java→Go→tsc LSP）：真 quickInfo `function add(a: number, b: number): number`
  + 缓存读 0.0104ms + 换代丢弃，6/6；
- `TsgoAssemblyTest`（装配开关）：未配置 NOOP / 配置后真实 client，5/5；
- Go 全量 `go test ./...` 绿、`go vet` 干净；`build_main_kotlin.sh` 159 classes；
  `run_byid_verify.sh` 16/16；`run_psi_api_verify.sh` real assertion failures=0。

**边界（诚实）**：
- 装配靠系统属性开关，默认关闭——真实 IDE 用户需配置 tsc/tsgoserver 路径才能看到 quickInfo；
  这是「可灰度生产装配」，不是开箱即用。
- hover 预取按语义 token 起点，用户 hover 非符号位置（空白处）读不到缓存，降级静态壳——
  与原生 IDE hover 只在符号上有文档的行为一致。
- 配置 tsgo 后端后，诊断/补全/语义高亮也一并从 NOOP 变真实（同一份 rpc），不只是 hover。
- `run_platform_test_262.sh` 是 Kotlin 迁移前的旧 javac 脚本，单独编译 Java 找不到 Kotlin 类
  （`RemoteTokenTypes` 等）而失败——历史遗留，与本次改动无关；活跃回归走 `run_byid_verify.sh`
  等先调 `build_main_kotlin.sh` 的脚本。
