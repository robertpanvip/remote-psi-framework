# Remote PSI Runtime — Snapshot 生命周期设计

## 1. 状态机

```
           Go 构建                fsync+rename            IPC 发布           Kotlin 映射
  [BUILDING] ────────→ [STAGED.tmp] ────────→ [PUBLISHED.bin] ────────→ [MAPPED]
                                                    │                        │
                                                    │                   租约归零
                                                    │                        ▼
                                                    └──────────────→ [RECLAIMED] → 删除文件
```

- **BUILDING**：Go 写 `.tmp`，Kotlin 绝不可见。
- **STAGED**：`.tmp` 写完并 fsync，尚未 rename。
- **PUBLISHED**：rename 为 `.bin` 后，通过 `SNAPSHOT_READY` 通知；可被映射。
- **MAPPED**：至少一个 Kotlin Reader 持有映射。
- **RECLAIMED**：无活跃租约且不是当前版本 → 关闭映射、删除文件。

## 2. 不可变性保证

- Snapshot 一旦 rename 为 `.bin`，内容**永不修改**；更新 = 生成新文件。
- Kotlin 以 `READ_ONLY` 映射，从源头杜绝写。
- 多个 Reader 可并发映射同一 Snapshot，无需锁（不可变 = 天然安全）。
- 这规避了 Java 文档"跨进程对映射内容可见性无保证"的警告——我们不依赖并发写可见性。

## 3. 身份与版本

| 标识 | 规则 |
|---|---|
| snapshotId | Go 全局递增；发布顺序即 ID 顺序 |
| version | Document 内容版本；严格递增；乱序响应丢弃 |
| treeId | 同一 Document 生命周期内不变 |

**乱序处理**：Go 的语义结果（Resolve/Rename）携带 `(snapshotId, version)`。Kotlin 收到后与当前 Snapshot 比对，`version < 当前` 或 `snapshotId != 当前` → 丢弃结果（防止过期 PSI 污染）。

## 4. 租约（Lease）管理

第一版**不实现跨进程原子引用计数**（避免 lock-free 复杂度），由控制通道显式管理：

```
Snapshot 5001: lease = 2   (Reader A + Reader B)
Snapshot 5002: lease = 1   (当前映射)
Snapshot 5003: lease = 0   → 可回收
```

- Kotlin 每次映射一个 Snapshot → 发送 `ACQUIRE_SNAPSHOT(snapshotId)`。
- Reader/PSI 树释放 → `RELEASE_SNAPSHOT(snapshotId)`。
- Go 维护 `snapshotId -> lease` 表；lease==0 且非当前版本 → 回收。
- Kotlin 插件关闭 → 释放全部租约 + `SHUTDOWN`。

> 说明：Lease 由控制通道管理意味着"租约是协作式的"。若 Kotlin 进程崩溃未释放，Go 依赖会话心跳/超时兜底——**Phase 5 已实现**（`lifecycle.Registry.ReclaimExpired` + `cmd/lifecycleserver` 的 `RECLAIM_EXPIRED` 消息）。时间采用逻辑时钟 tick（控制通道显式推进）保证测试确定性，真实部署可换单调 wall clock。

## 5. 异常场景处理

| 场景 | 处理 |
|---|---|
| **Go 崩溃** | 已发布 `.bin` 仍可被 Kotlin 读取（实测通过）；Kotlin 继续用当前 Snapshot；重连后 New Session |
| **Kotlin 崩溃** | Go 会话心跳超时 → 清理该 session 的全部 Snapshot 与租约 |
| **插件关闭** | Kotlin 释放所有映射与租约 → `SHUTDOWN`；Go 优雅退出 |
| **Snapshot 文件损坏** | reader 全量校验失败 → 拒绝加载 → 请求 Go 重发（fail-fast，绝不读越界内存） |
| **进程重启** | 使用新 sessionId，避免复用旧会话身份；旧 session Snapshot 清理 |
| **发布中途崩溃** | 只有 `.tmp` 残留，Kotlin 从不读取；Go 重启清理孤儿 `.tmp` |

## 6. Node ID 与 Snapshot 的关系

- `nodeId` 在 treeId 内跨 Snapshot 稳定（结构未变则复用）。
- PSI 缓存键必须是 `(snapshotId, nodeId)`——不同 Snapshot 的同名 nodeId 不能共用 PSI 对象。
- 旧 Snapshot 在租约归零前保持可读，确保持有旧 PSI 的 Read Action 不会读到被改写的数据。

## 7. 与 Document 的关系

- IntelliJ Document 是编辑内容的**权威**；Go Snapshot 是 AST/语义的**权威**。
- 用户编辑 → Document → CHANGE_DOCUMENT → Go 增量更新 → 新 Snapshot。
- Kotlin **绝不**用可变 Document 的文本覆盖旧 Snapshot 的文本（否则旧版本 PSI 读到新内容）。
- `getText()` 一律从 Snapshot 自带的 SourceText 解码。

## 8. 第一版简化边界

- 不做跨进程原子 refcount（用控制通道 Lease）。
- 不做双缓冲实时可变内存（用不可变 Snapshot + 文件发布）。
- 不做 Snapshot 压缩（体积换简单性，Phase 8 再评估）。
- 单文件 < 2GB（规避 MappedByteBuffer 上限）；超限走分片（Phase 8）。

## 9. Document↔PSI↔Snapshot 一致性状态机（整改新增）

Kotlin 侧由 `RemotePsiSession` 统一管理三个权威指针：`documentVersion`（单调递增）、
`currentSnapshot`（当前代 Reader）、`psiGeneration`（PSI 换代计数）。

```
 CURRENT ──编辑──→ DIRTY ──发起解析──→ PARSING ──快照就绪──→ SWITCHING ──→ CURRENT
    ▲                                                            │
    └──────────────── 结果过期（丢弃，保持原状态）────────────────┘
```

不变式（全部有一致性测试 A–I 覆盖，见 `RemotePsiSessionConsistencyTest`）：

| 不变式 | 保证 |
|---|---|
| 版本单调 | snapshot 就绪回调做 `(documentId, documentVersion, snapshotId)` 三重身份校验，任一不符即丢弃 |
| 过期结果丢弃 | PARSING/DIRTY 期间新编辑使在途结果作废；结果到达时 dv 不匹配 → 丢弃，**不降级** CURRENT |
| PSI 不可变绑定 | 旧 PSI 元素继续指向旧 Snapshot（不重指向新 Snapshot）；新查询走 Session current 指针 |
| 旧代释放安全 | `releaseGeneration` 禁止释放当前代；旧 Reader 关闭后其 PSI `isValid()==false`，访问返回干净失败 |
| 快照打开失败 | CURRENT/DIRTY 保持，session 标记语义过期（isSemanticStale），可重试 |

解析调度约束：**不在 Read Action 内同步等待 Go Runtime**。`RemoteDocumentSync` 的编辑
回调经 `invokeLater` 调度（EDT+写锁内执行写入），无 `invokeAndWait`；解析由
`RuntimeParseBridge` 在后台线程发起，回调线程只做 Session 状态提交。

