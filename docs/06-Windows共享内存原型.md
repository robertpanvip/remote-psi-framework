# Remote PSI Runtime — Windows 共享内存原型设计

> ⚠️ **环境声明**：当前沙箱为 Ubuntu 24.04 / Linux 6.6，**无法实测 Windows**。本文件给出 Windows 后端的静态设计；已在 Linux 上实测的部分标注清楚。不要将本文件视为"Windows 已验证"。

## 1. 机制对应关系（概念等价，API 不同）

| 能力 | Linux（已实测） | Windows（设计，未实测） |
|---|---|---|
| 文件映射 | `mmap` / Java `FileChannel.map` | `CreateFileMapping` + `MapViewOfFile` / Java `FileChannel.map` |
| 跨进程共享 | 映射同一文件 | 映射同一命名/文件映射对象 |
| 只读视图 | `PROT_READ` / `READ_ONLY` | `PAGE_READONLY` / `FILE_MAP_READ` |
| 发布 | rename 原子替换 | `MoveFileEx(MOVEFILE_REPLACE_EXISTING)` |
| 控制通道 | Unix Domain Socket | Named Pipe (`\\.\pipe\...`) |

**关键点**：Java 侧 `FileChannel.map(READ_ONLY, ...)` 是跨平台的，Windows 上 JVM 内部走 `MapViewOfFile`。因此**只要双方映射同一文件**，机制与 Linux 等价；Go 侧需针对 Windows 提供 `CreateFileMapping` 后端。

## 2. Go 的 Windows 后端（设计）

- 抽象接口 `MmapBackend`：`Map(path, readonly) ([]byte, error)` / `Unmap`。
- Linux 实现：已用 `syscall.Mmap` / 标准文件 I/O 验证。
- Windows 实现（Phase 8/交付前置）：用 `golang.org/x/sys/windows` 的 `CreateFileMapping` + `MapViewOfFile`，或更简单——**Go 侧只写文件，不做 mmap**（本原型即如此：Go 用普通文件写 + fsync，Java 用 mmap 读）。这大幅简化 Windows 适配：Go 不需要 Windows mmap，只需文件写 + `MoveFileEx` 原子发布。

> **推荐**：第一版 Go 端**不做 mmap，只做文件写入**（当前原型已验证），Java 端做 mmap 读。这样 Windows 兼容性风险主要落在 Java（跨平台）与文件发布语义上，Go 侧无平台特定代码。这也符合"共享内存负责数据读取"的职责划分——写入方用文件写即可。

## 3. Windows 特有风险（需真机验证）

1. **被映射文件不能删除**：Windows 上文件被 `MapViewOfFile` 映射后无法删除（与 Linux 不同）。回收 Snapshot 前必须先 `UnmapViewOfFile`/`CloseHandle`。Java 侧 `MappedByteBuffer` 的释放依赖 GC/Unsafe.invokeCleaner，**不确定**——需要在 Windows 上实测"旧 Snapshot 能否被删除"。
2. **文件锁语义**：Windows 对打开文件的共享模式更严格；Go 写 `.tmp` 与 Kotlin 读 `.bin` 不冲突，但需验证 rename 覆盖正在被映射的旧文件时是否成功。
3. **路径与大小写**：`\\.\pipe\` 命名、路径分隔符、大小写不敏感，需在路径处理上适配。
4. **Named Pipe 权限**：本地 Named Pipe 的 ACL 需确保同用户进程可连接。

## 4. 控制通道（Windows Named Pipe）

- 服务端（Go）：`CreateNamedPipe("\\\\.\\pipe\\remote-psi-<session>", ...)`。
- 客户端（Kotlin/Java）：Java 标准库无 Named Pipe 客户端，第一版可先用**本地 TCP (localhost, 随机端口)** 作为跨平台控制通道（方案允许"必要时使用本地 TCP"），避免引入 JNA。Windows Named Pipe 列为 Phase 8 优化项。
- 消息帧：4 字节长度前缀 + UTF-8 JSON（或后续二进制帧）。

## 5. 第一版 Windows 实施方案（推荐）

```
Go (Windows)              共享文件                    JVM (Windows)
  |  普通文件写 + fsync      |                            |
  |  MoveFileEx 原子发布  ──→ snapshot-<id>.bin          |
  |                         ←── FileChannel.map(READ_ONLY) ──|
  |  TCP localhost 控制通道 <──── RPC/通知 ────────────────|
```

- Go 端：纯文件写，**无 mmap、无 JNI**（当前原型已验证该模式）。
- JVM 端：`FileChannel.map`（跨平台 API）。
- 控制通道：本地 TCP（跨平台，避免 JNA/JNI）。
- 需真机验证：映射文件删除语义、rename 覆盖行为、TCP 回环稳定性。

## 6. 与 Linux 原型的差异清单

| 项 | Linux 原型 | Windows 第一版 |
|---|---|---|
| Go 写快照 | 普通文件 + fsync + rename | 同（平台无关） |
| Java 读快照 | FileChannel.map | 同（平台无关 API） |
| 二进制 ABI | 已验证 | 同（平台无关） |
| 控制通道 | 文件通知（原型用 stdout） | 本地 TCP |
| 文件删除/回收 | Linux 语义 | **需真机验证**（Windows 差异） |

## 7. 交付前置条件

在真实 Windows + Java 21 环境完成 Phase 1 回归（双端一致性、旧快照回收、文件删除）之前，**不得宣称"第一版支持 Windows"**。这是硬性验收门。
