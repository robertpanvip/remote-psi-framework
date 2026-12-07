# 11. SharedMemory Core（Phase 10 第一阶段）

## 1. 目标与定位

在 Snapshot v2 的"文件即 Generation"模型之上，增加**共享内存 arena 载体**：
同一块 `/dev/shm` 内存内管理多代 Snapshot + 原子发布，为后续命令环（Command Ring）
打地基。**slot 内容就是 Snapshot v2 原始二进制，一行协议不改**——所有校验
（`SnapshotValidator` 五层）与查询路径（零 IPC mmap 直读）原样复用。

定位（与 docs/02 分层一致）：
- 数据通道：arena 内 slot（Go 写 → Java 读，零复制）
- 命令通道：**尚未实现**（第二阶段 SPSC ring buffer），语义 RPC 仍走 TCP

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
├── slots[i]              slotHeader(64B: epoch/snapshotID/dataSize/reserved)
│                         + Snapshot v2 原始二进制 (dataSize)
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
- **slot 回收**：轮转复用（i % slotCount），epoch 区分同一 slot 的先后代；
  引用计数式旧代回收留待第二阶段与命令环一起设计。

## 5. 验证（`integration/verify_shm.py`，17 项全绿）

| 场景 | 内容 |
|---|---|
| 1 逐代发布观察 | Java 先挂起等待首代 → server 逐代发布不同源码 → 五层校验 + 全树 DFS，逐代与 expect 比对 |
| 2 高频竞态 | 100 代 @5ms 轮转 4 slot，Java 持续 openActive 零 InvalidSnapshotException；snapshotId 单调不回退 |
| 3 崩溃恢复 | server 发布 3 代后 SIGKILL（无 unlink）→ Java attach 读最后已发布代，内容与 expect 一致 |
| 4 孤儿清理 | 崩溃残留 arena 可被管理方回收；正常退出自动 unlink |

## 6. 当前边界（诚实标注）

- **Linux-only**：Windows 需内存映射文件方案（不能删打开中的文件 → arena
  预留 + `DELETE_ON_CLOSE`），未实现未验证。
- **观察原型**：Java 读端尚未接入 `RemotePsiSession` 换代框架；当前是独立
  transport demo，文件路径 transport 仍是默认。
- **命令通道未实现**：语义操作仍走 TCP；ring buffer 是第二阶段。
- **MSYNC 落盘**：shm 场景 fsync 语义上近似无用（掉电共享内存不持久），
  当前保留 msync 是为了复用崩溃测试的确定性；第二阶段评估去掉。

## 7. 第二阶段计划

1. Java 读端接入 `RemotePsiSession`（`RemoteRuntime` SPI 增加 shm transport）
2. SPSC Command Ring（Java→Go 命令 / Go→Java 结果），复用现有预注册命令契约，
   顺带解决 R33（语义 RPC 无超时）
3. 多代 slot 引用计数回收 + Windows 方案
4. 平台测试回归（真实 IDEA 2026.2）
