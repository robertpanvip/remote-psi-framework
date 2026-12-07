# Remote PSI Runtime — Kotlin PSI 适配层设计

## 1. 实现路线选择（基于真实源码验证）

| 路线 | 做法 | 结论 |
|---|---|---|
| **A. Light PSI（选定）** | 继承 `LightElement`/自实现 `PsiElement`，`getNode()` 返回 null | ✅ 官方 `LightElement.getNode()` 就是返回 null；基础能力够用 |
| B. 本地 AST 适配 | Kotlin 依据 Snapshot 重建 ASTNode，再建 PSI | ⏸ 作为后续兼容方案，第一阶段不实现；工作量与内部 API 依赖高 |

**选择 A 的源码依据**：`LightElement.java` 第 149-152 行 `getNode() { return null; }`；`PsiNamedElement.java` 仅 `getName/setName` 两方法。

## 2. 类结构

```
PsiElement (interface)
  └─ RemotePsiElement (abstract, 包装 nodeId + snapshotId)
       ├─ RemotePsiFile        implements PsiFile
       ├─ RemotePsiNamedElement implements PsiNamedElement
       │    └─ RemotePsiFunction / RemotePsiClass / RemotePsiIdentifier
       └─ RemotePsiReferenceHost
```

- **Node Type Factory**：根据 `typeId` 映射具体 PSI 类，不把所有节点做成同一类。
- **按需创建**：`RemotePsiFactory.create(snapshotId, nodeId)` 用 `ConcurrentHashMap` 缓存，但不预先创建整棵树。

## 3. 核心实现示意（结构示意，需按目标 SDK 补齐接口）

```kotlin
data class PsiKey(val snapshotId: Long, val nodeId: Long)  // nodeId 为不透明位模式

abstract class RemotePsiElement(
    protected val manager: PsiManager,
    protected val reader: SnapshotReader,
    val snapshotId: Long,
    val nodeId: Long
) : LightElement(manager, manager.project /* 语言需按实际注册 */) {

    private val record: NodeRecord by lazy { reader.getNode(nodeId) }

    override fun getTextRange(): TextRange =
        TextRange(record.startUtf16, record.endUtf16)   // 本地读，无 RPC

    override fun getText(): String = reader.getText(nodeId) // 本地解码，无 RPC

    override fun getParent(): PsiElement? =
        record.parentIndex.takeIf { it != INVALID_INDEX }
            ?.let { factory.create(snapshotId, reader.nodeIdAt(it)) }

    override fun getFirstChild(): PsiElement? = childAt(record.firstChildIndex)
    override fun getNextSibling(): PsiElement? = childAt(record.nextSiblingIndex)

    override fun isValid(): Boolean = reader.isSnapshotAlive(snapshotId)

    // 修改类操作：不直接改 PSI，抛异常引导走 Document/RPC
    override fun setName(name: String): PsiElement =
        throw IncorrectOperationException("Use remote rename: RENAME RPC -> TextEdit")
}
```

> **注意**：`RemotePsiFile` 必须实现 `getViewProvider(): FileViewProvider`（`PsiFile` 强制），并处理 `getNode(): FileASTNode`。第一版复用宿主 `VirtualFile`，用最小 `LightVirtualFile`/`FileViewProvider` 适配，仅把 PSI 树来源替换为远程 Snapshot。这是 Phase 4 的重点与最大不确定性。

## 4. 必须实现的方法清单（高频，全部本地读）

| 方法 | 数据来源 | 是否 RPC |
|---|---|---|
| `getText()` | Snapshot SourceText 按字节范围解码 UTF-8 | ❌ |
| `getTextRange()` | NodeRecord.startUtf16/endUtf16 | ❌ |
| `getTextLength()` | endUtf16 - startUtf16 | ❌ |
| `getParent()` | parentIndex → nodeId | ❌ |
| `getFirstChild()/getLastChild()` | firstChildIndex / 兄弟链尾 | ❌ |
| `getNextSibling()/getPrevSibling()` | nextSiblingIndex / 反向链 | ❌ |
| `getChildren()` | firstChild → nextSibling 遍历 | ❌ |
| `getContainingFile()` | 沿 parent 到 FILE 节点，或缓存 File 引用 | ❌ |
| `findElementAt(offset)` | 按 UTF16 范围在节点表定位 leaf | ❌ |
| `getName()` (Named) | nameOffset/nameLength | ❌ |
| `getReference()/getReferences()` | 返回 RemotePsiReference（resolve 时才 RPC） | ❌（构造）/ ✅（resolve） |
| `setName()` | 走 RENAME RPC → TextEdit | ✅ |

## 5. 缓存策略

- 键：`(snapshotId, nodeId)`，**绝不能只用 nodeId**（跨版本误用）。
- 值：`RemotePsiElement` 实例，按需创建。
- 同一 Snapshot 同一 nodeId 返回同一对象（引用相等）。
- Snapshot 失效 → 整批缓存失效（按 snapshotId 分组，便于回收）。
- nodeId 用 Long 存但**禁止数值比较**；排序/哈希用无符号语义。

### 已实现的查询索引（Phase 2，实测通过）

- **nodeId → index O(1) 索引**：`SnapshotReader.getNode(nodeId)/indexOf(nodeId)`，惰性 `HashMap<Long,Long>`。
  - 关键：用 `Long` 包装类做 key，`equals/hashCode` 基于 64 位模式，**天然规避 uint64/有符号 long 不一致**（R5）。
  - 实测 7 万节点：线性 17.3ms → O(1) 0.0003ms。
- **findElementAt 二分**：`SnapshotReader.findElementAt(offsetUtf16)`，惰性构建按 `startUtf16` 升序的叶子区间数组（`FLAG_LEAF` 节点），二分找最后一个 `start <= offset` 并检查 `offset < end`，落在叶子间隙返回 null。O(log n)。
  - 28 个偏移的二分结果与 Go 权威输出逐点一致。
  - 依赖解析器正确标记 FLAG_LEAF（玩具解析器已修正：标识符/数字/参数名均标 leaf）。

## 6. Reference / Resolve（低频，异步）

```kotlin
class RemotePsiReference(
    private val host: RemotePsiElement,
    private val rpc: RpcClient
) : PsiReferenceBase<RemotePsiElement>(host) {
    override fun resolve(): PsiElement? =
        rpc.resolve(host.snapshotId, host.nodeId)  // 结果带 snapshotId+version
            ?.takeIf { it.version == host.reader.documentVersion }  // 过期丢弃
            ?.let { factory.create(it.snapshotId, it.nodeId) }
}
```

- `resolve()` 可能被平台在 Read Action 中同步调用——第一版返回**当前已知**的解析结果（本地缓存/预取），新请求异步；**绝不在 Read Action 中阻塞等待 Go**。
- Rename/FindUsages/Completion 走异步 RPC + 后台线程，结果回写 Document（WriteCommand）。

## 7. 线程模型合规

- 所有 getter：**Read Action 内的纯内存读**，不 wait、不 RPC、不 I/O。
- 语义请求：后台线程异步；结果校验 snapshotId/version 后更新。
- Document 修改：`WriteCommandAction` 中执行 TextEdit。
- 禁止：`getNode()` 内构造 ASTNode（第一版返回 null）；getter 内 `runBlocking` 等 Go。

## 8. 已验证 / 未验证 PSI 接口清单（交付必备）

**已验证可消费**（源码+原型证据）：getText/getTextRange/getParent/getChildren/first/last/next/prev/containingFile/findElementAt/getName/getReference、PsiNamedElement、PsiReference 基础导航。

**未验证/已知受限**：`getNode()==null` 导致依赖 ASTNode 的 API、`getViewProvider` 完整语义、FileASTNode、PsiTreeUtil 中依赖 node 的部分、StubIndex、语法高亮 Lexer 集成、复杂 inspection。**第一版不宣称支持这些**，需在 Phase 4 逐项集成测试确认。

## 9. Phase 3 实现落地（真实 SDK 编译验证，2026-12-07）

**已实现**（`intellij-adapter/src/main/java/dev/remotepsi/psi/`）：

| 类 | 职责 | 关键实现 |
|---|---|---|
| `RemotePsiElement extends LightElement` | 通用元素 | 覆盖 getText/getTextRange(UTF-16)/getParent/getChildren/first/last/next/prev/findElementAt/getContainingFile/isValid；getNode() 显式返回 null |
| `RemotePsiFile implements PsiFile` | 文件根 | 惰性 FileViewProvider、getPsiRoots/getOriginalFile/getModificationStamp；getVirtualFile()=null（内存文件） |
| `RemoteFileViewProvider` | 内容视图 | getContents() 返回 Snapshot 源码文本；isPhysical=false、isEventSystemEnabled=false |
| `RemotePsiNamedElement implements PsiNamedElement` | 命名元素 | getName 直读 node.name；setName 抛 IncorrectOperationException（走 Document） |
| `RemotePsiReference implements PsiReference` | 引用 | 基础属性直读；resolve() 委托 SemanticRpcClient，NOOP 立即返回 null |
| `RemotePsiFactory` | 工厂/缓存 | key=(snapshotId,nodeId)，根节点预置缓存；按 typeId/FLAG_NAMED 分派类型 |
| `RemotePsiManager` | 门面 | 按 document 管理活跃 Snapshot，按 snapshotId 保留旧版本工厂 |
| `SemanticRpcClient` | 语义 RPC 抽象 | resolve/findUsages/rename；NOOP 零阻塞；Phase 7 接真实通道 |

**编译验证**：下载真实 `ideaIC 2023.3.8`（class major 52，Java 8 字节码，Java 20 可加载），提取 `app-client.jar`(LightElement/PsiElementBase)、`util-8.jar`(PsiElement) 等 30 个 jar 作为 classpath，`javac` 编译全部适配层通过（15 class）。**未使用任何 mock PSI 类**。

**行为验证**（`build_and_test.sh`，21 项断言全绿）：PsiFile 契约、isValid、ViewProvider 内容、getText/getTextRange、父子兄弟遍历、findElementAt 二分、命名元素 getName、PSI 对象缓存身份、零 RPC resolve、ASTNode 边界、toString。

**实测中发现并修复的 bug**：根节点创建后未放入 PsiFactory 缓存，导致 `child.getParent()` 通过 nodeId 重建出一个普通 `RemotePsiElement` 而非原 `RemotePsiFile`，对象身份不一致（`==` 失败）。修复：构造时把根节点以 `(snapshotId, rootNodeId)` 写入缓存。这是"发现问题即视为 bug 并解决"原则的落地。

**与 Phase 4 的边界**：本阶段用 `TestPsiManager`（extends 真实 PsiManager，19 个方法最小实现）提供宿主句柄，被测对象是我方 PSI 逻辑，**不替代**完整 IDE 集成测试。`PsiManager.findFile`、PsiViewer、PsiTreeUtil/Visitor、导航仍属 Phase 4 门控。

## 10. Phase 4 真实 IDE 集成结论（2026-12-07）

**门控结果：通过。** 用 `RemotePsiPlatformTest extends PlatformTestCase` 在真实 ideaIC 2023.3.8 运行时（真实 `PsiManagerImpl`，非 mock）验证了平台工具对远程 PSI 的消费能力：

| 平台工具 | 结果 |
|---|---|
| `PsiTreeUtil.treeWalkUp` | PASS（2 nodes） |
| `PsiTreeUtil.findChildrenOfType` | PASS（7） |
| `PsiTreeUtil.getDeepestFirst` | PASS |
| `PsiElementVisitor.acceptChildren` | PASS（7） |
| `PsiManager.areElementsEquivalent` | PASS |
| `PsiNamedElement.getName` | PASS（4 中文实名） |
| `getNode()=null` 边界 | 确认：依赖 ASTNode 的 API 不可用，纯结构遍历正常 |

**直接回答方案第一优先问题**：Light PSI 能满足基础导航（遍历/文本/命名）需求，无需在 Kotlin 重建 AST。

**真实环境踩坑（已固化到 run_platform_test.sh）**：Java 20 需全套 `--add-opens/--add-exports`；需 `java.system.class.loader=PathClassLoader` 与 `idea.platform.prefix=Idea`；测试 class 必须打 JAR（PathClassLoader 无法从裸目录加载 `$N` 内部类）。

**实测发现并修复的 bug**：
1. `RemoteLanguage` 重复 `new` 相同 ID → `ImplementationConflictException`（Language 构造器注册全局表）→ 新增 `getInstance()` 单例工厂。
2. `PsiNamedElement.getName()` 契约是 `@Nullable`，测试误判非空 → 修正断言。

**边界（→ Phase 6）**：`PsiManager.findFile`/PsiViewer UI/导航需将 FileViewProviderFactory 注册到平台 EP 并绑定 VFS（plugin.xml 声明），属 VFS/Document 集成范畴，本阶段不伪造。
