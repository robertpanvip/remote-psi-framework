# 11. SharedMemory Core（Phase 10 第一阶段）

## 1. 目标与定位

在 Snapshot v2 的"文件即 Generation"模型之上，增加**共享内存 arena 载体**：
同一块 `/dev/shm` 内存内管理多代 Snapshot + 原子发布，为后续命令环（Command Ring）
打地基。**slot 内容就是 Snapshot v2 原始二进制，一行协议不改**——所有校验
（`SnapshotValidator` 五层）与查询路径（零 IPC mmap 直读）原样复用。

定位（与 docs/02 分层一致）：
- 数据通道：arena 内 slot（Go 写 → Java 读，零复制）
- 命令通道：arena 尾部一对 SPSC 字节环（Java 写请求 → Go 读执行 → Go 写结果，
  见 §4.2）；payload 复用既有 line-JSON 命令协议（零新协议），带超时（R33 修复）。
  语义查询客户端当前仍走 TCP（命令环只承载 CHANGE_DOCUMENT/PING/QUERY 等文档命令）

## 2. Arena 布局（`runtime-go/shm/arena.go` ↔ `runtime-kotlin/.../shm/ShmArenaReader.java`）

```
/dev/shm/<arena>                          一个文件 = 一个 arena
├── GlobalHeader (256B, LE)
│   0  magic              0x3153_5249_5350_5249
│   8  protocolVersion    1
│   16 arenaSize
│   24 slotCount
│   32 slotStride         (页对齐；单 slot 容量 = stride-64)
│   40 dataOffset         (slot 0 起点 = 256)
│   48 activeSlot         原子写；~0 = 未发布
│   56 publishEpoch       每次发布 +1（原子写）
│   64 serverPid
│   72 heartbeatUnixMs
│   80 cmdOffset          (请求环绝对偏移；0=未启用命令，-commands 模式 >0)
│   88 cmdCapacity        (请求环 data 字节数，2 的幂)
│   96 respOffset         (结果环绝对偏移)
│   104 respCapacity      (= cmdCapacity)
├── slots[i]              slotHeader(64B: epoch/snapshotID/dataSize/refCount@24)
│                         + Snapshot v2 原始二进制 (dataSize)
├── requestRing           命令模式追加：header(16B head/tail) + data[cmdCapacity]
└── responseRing          header(16B head/tail) + data[cmdCapacity]
```

## 3. 发布协议（防撕裂读，双检查点）

Go 发布方（`shm.Writer.Publish`）：
1. 写 slot 数据 + slotHeader.epoch → msync
2. `atomic.StoreUint64(publishEpoch)`，再 `atomic.StoreUint64(activeSlot)`（发布序）

Java 读方（`ShmArenaReader.openActive`）：
1. `getAcquire(activeSlot)` + `getAcquire(publishEpoch)`
2. 读目标 slotHeader.epoch，与 GlobalHeader.publishEpoch 比对；不一致 → 重试
3. 映射 slot 数据区间 → `SnapshotValidator.validate()`（五层）→ snapshotId 与
   slotHeader 声明值复核（slot 复用 ABA 防线）

**实测要点（必须写进实现规范）**：`MethodHandles.byteBufferViewVarHandle` 对
direct ByteBuffer 的 int 坐标单位是**字节**（不是元素索引）；`get` 不检查对齐，
`getAcquire` 强制 8 字节对齐。本布局全部 u64 字段天然对齐。此语义经
`/tmp` 实验与 17 项集成验证双重确认，误按"元素索引"实现会静默读错位。

## 4. 生命周期

- **正常退出**：server `Unlink()`（Linux unlink 后已映射读者不受影响，新读者
  无法 open）→ `Close()`。这是 shm 载体相对固定文件的核心回收优势（对照 R4：
  Windows 上被映射文件无法删除）。
- **崩溃**：arena 残留（SIGKILL 不可能执行清理）；验证脚本按"server 管理方负责
  回收"的契约清理。epoch 单调 + snapshotId 复核保证残留 arena 上不会误读旧代。
- **slot 回收（reader pin / 引用计数）**：slotHeader@24 是跨进程原子 refCount。
  Java 打开 slot 时 `getAndAdd(+1)`，Reader `close()` 钩子中 `getAndAdd(-1)`；
  Go 发布前从 preferred slot 起扫描，只选 refCount==0 的 slot，全部被 pin 时
  **等待释放而非覆写**。这是实测驱动的修复：早期版本轮转覆写导致旧代 Reader
  的 mmap 文本从 `gen32` 静默变成 `gen40`——共享内存场景最危险的静默数据损坏。
  平台测试 `testOldGenerationMappingIsImmutableAcrossSlotReuse` 连续 8 次换代
  后断言旧代内容不变，防回归。

## 4.1 与 RemotePsiSession 的集成（第二阶段第 ① 步）

- **SnapshotSource 抽象**：`dev.remotepsi.runtime.SnapshotSource` 把"快照从哪来"
  与状态机解耦；`RuntimeSupport.FileSnapshotSource`（文件）与
  `dev.remotepsi.shm.ShmSnapshotSource`（arena slot）双实现。
  `RemotePsiSession.bindInitial/onSnapshotReady` 与 `RuntimeParseBridge` 均接受
  Source；原 Path 签名保留为委托，旧测试零改动。
- **ShmRemoteRuntime**：`RemoteRuntime` 的 arena transport 实现，Loader id
  `shm-arena`（配置 `arenaPath`）；`openDocument` 等首次发布，`requestSnapshot`
  等 epoch 前进后返回新 Source，身份校验（docId/dv/snapshotId）与过期丢弃
  完全复用 Session 状态机。
- **边界**：arena 为单文档；`fullText` 参数不参与发布（权威文本由 server 侧决定）。

## 4.2 SPSC 命令环（第二阶段第 ② 步）

arena 尾部可选追加一对**无锁 SPSC 字节环**（`-commands` 模式启用）：

```
Java(Adapter)  ──写 requestRing──▶  Go(shmserver 命令循环)
Java(Adapter)  ◀──写 responseRing──  Go(应用 edits→重解析→Publish 新代)
```

- **布局**：`ring = header(16B: head u64 + tail u64) + data[cap]`（cap 为 2 的幂）。
  head 由 producer 独占 store、consumer load-acquire；tail 反之。单生产者单消费者
  → 零 CAS 竞争、零进程内锁（崩溃后无锁泄漏，对照锁方案的死锁风险）。
- **帧格式**：`[u32 payloadLen][u32 flags][u64 requestId][payload]`，可跨 data 末尾
  环绕两段读写；payload = line-JSON（与 documentserver 既有命令契约完全一致）。
- **命令集**（预注册，拒绝未知 op）：`PING` / `QUERY_DOCUMENT` / `OPEN_DOCUMENT` /
  `CHANGE_DOCUMENT`（UTF-16 edits → ApplyTextEdits → tree.Parse → snapshot.Build →
  Publish 新代，响应带 version/snapshotId/activeSlot/nodeId 复用统计）/ `SHUTDOWN`。
- **超时语义（修复 R33）**：`ShmCommandChannel.call(cmd, timeoutMs)` 带 deadline，
  后端挂起/崩溃时抛 IOException，**绝不永久阻塞**（对比 TcpRpcChannel.readLine
  无超时）。SIGSTOP server 后 Java call 在 timeoutMs 内超时、SIGCONT 后恢复，
  已由 `verify_shm_cmd.py` 实测。
- **数据面与命令面分离**：data ring 只传命令/结果，Snapshot 数据仍走 slot 零复制 mmap；
  `updateDocument` 发命令后等 epoch 前进，descriptor 从新代构造，身份校验与过期
  丢弃完全复用 `RemotePsiSession` 状态机。
- **背压**：环满时 producer 退避 yield（不丢命令）；响应环满时 Go 退避重试。

## 5. 验证（`integration/verify_shm.py` 17 项 + `verify_shm_cmd.py` 15 项）

| 场景 | 内容 |
|---|---|
| 1 逐代发布观察 | Java 先挂起等待首代 → server 逐代发布不同源码 → 五层校验 + 全树 DFS，逐代与 expect 比对 |
| 2 高频竞态 | 100 代 @5ms 轮转 4 slot，Java 持续 openActive 零 InvalidSnapshotException；snapshotId 单调不回退 |
| 3 崩溃恢复 | server 发布 3 代后 SIGKILL（无 unlink）→ Java attach 读最后已发布代，内容与 expect 一致 |
| 4 孤儿清理 | 崩溃残留 arena 可被管理方回收；正常退出自动 unlink |
| 5 旧代不可变性（平台测试） | 旧 Reader pin 住 slot，连续 8 次换代后旧代 snapshotId/文本完全不变 |

命令环验证（`verify_shm_cmd.py`，15 项全绿）：PING 往返、CHANGE_DOCUMENT 换代 +
权威文本更新、snapshotId 递增、version 单调拒绝、未知 op 拒绝、**SIGSTOP 超时
（R33）/SIGCONT 恢复**、SHUTDOWN 正常 unlink、崩溃后 call 超时 + 孤儿清理。
平台测试 `testCommandChannelDrivesUpdateDocument` 在真实 IDEA 2026.2 验证命令环
驱动的 `updateDocument` → 新代 → PSI 文本含 Go 权威编辑。

## 6. 当前边界（诚实标注）

- **Linux-only**：Windows 需内存映射文件方案（不能删打开中的文件 → arena
  预留 + `DELETE_ON_CLOSE`），未实现未验证。
- **命令环单文档、单消费者**：一个 arena 一个文档；请求/结果环各一个消费者线程
  （shmserver 单 goroutine 串行 dispatch）。多文档路由、并发命令需后续设计。
- **语义查询仍走 TCP**：命令环当前承载文档命令；resolve/findUsages/rename 等仍走
  TcpSemanticRpcClient（其无超时 KNOWN-ISSUE 见 R33，命令环通道本身已带超时）。
- **pin 泄漏风险（R37）**：旧 PSI 长期不释放 → 对应 slot 被永久 pin；
  64 slot 耗尽后 server 等待（不静默覆写）。旧代显式释放（租约回收）
  机制尚未补齐。
- **MSYNC 落盘**：shm 场景 fsync 语义上近似无用（掉电共享内存不持久），
  当前保留 msync 是为了复用崩溃测试的确定性。

## 7. 下一阶段计划

1. 旧代显式释放与 pin 回收（R37），避免长期运行 slot 耗尽
2. 命令环承载语义 RPC（resolve/findUsages/rename），统一通道并解决 R33 的语义侧
3. Windows 内存映射文件方案（arena 预留 + `DELETE_ON_CLOSE`）
