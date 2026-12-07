package dev.remotepsi.shm;

import dev.remotepsi.reader.SnapshotReader;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * SharedMemory Core 读端（Phase 10 第一阶段，Linux）。
 *
 * 映射 /dev/shm arena 的 GlobalHeader，load-acquire 读 activeSlot/publishEpoch；
 * 打开 active slot 时对 slotHeader.epoch 做二次校验 + 重试——
 * 两个检查点构成防撕裂读协议：读者永远看到的是一次完整发布的代。
 *
 * 与 Go 侧 runtime-go/shm/arena.go 的布局常量一一对应（docs/11 §2）。
 */
public final class ShmArenaReader implements AutoCloseable {

    // ---- GlobalHeader 布局（字节偏移，小端）----
    public static final int GLOBAL_HEADER_SIZE = 256;
    static final int OFF_MAGIC = 0;
    static final int OFF_PROTOCOL_VERSION = 8;
    static final int OFF_SLOT_COUNT = 24;
    static final int OFF_SLOT_STRIDE = 32;
    static final int OFF_DATA_OFFSET = 40;
    static final int OFF_ACTIVE_SLOT = 48;
    static final int OFF_PUBLISH_EPOCH = 56;
    static final int OFF_SERVER_PID = 64;
    static final int OFF_HEARTBEAT = 72;
    static final int OFF_CMD_OFFSET = 80;
    static final int OFF_CMD_CAPACITY = 88;

    // ---- slotHeader 布局（slot 区间内字节偏移）----
    public static final int SLOT_HEADER_SIZE = 64;
    static final int SLOFF_EPOCH = 0;
    static final int SLOFF_SNAPSHOT_ID = 8;
    static final int SLOFF_DATA_SIZE = 16;
    static final int SLOFF_REFCOUNT = 24;  // Go 发布方只选 refCount==0 的 slot

    public static final long MAGIC = 0x3153_5249_5350_5249L;
    public static final long NO_SLOT = 0xFFFF_FFFF_FFFF_FFFFL;
    public static final int PROTOCOL_VERSION = 1;

    /** epoch 校验重试上限（发布以 60ms 级间隔发生，重试窗口远小于此） */
    static final int MAX_EPOCH_RETRIES = 1000;

    private static final VarHandle LONG_VIEW = MethodHandles.byteBufferViewVarHandle(
            long[].class, ByteOrder.LITTLE_ENDIAN);

    private final Path path;
    private final FileChannel channel;
    private final ByteBuffer global;
    private final long slotCount, slotStride, dataOffset;

    private ShmArenaReader(Path path, FileChannel channel, ByteBuffer global,
                           long slotCount, long slotStride, long dataOffset) {
        this.path = path;
        this.channel = channel;
        this.global = global;
        this.slotCount = slotCount;
        this.slotStride = slotStride;
        this.dataOffset = dataOffset;
    }

    public static ShmArenaReader open(Path arenaPath) throws IOException {
        FileChannel ch = FileChannel.open(arenaPath, StandardOpenOption.READ);
        try {
            ByteBuffer g = ch.map(FileChannel.MapMode.READ_ONLY, 0, GLOBAL_HEADER_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN);
            long magic = getLong(g, OFF_MAGIC);
            if (magic != MAGIC) {
                throw new IOException("bad arena magic: " + Long.toHexString(magic));
            }
            long proto = getLong(g, OFF_PROTOCOL_VERSION);
            if (proto != PROTOCOL_VERSION) {
                throw new IOException("unsupported arena protocol: " + proto);
            }
            long slotCount = getLong(g, OFF_SLOT_COUNT);
            long slotStride = getLong(g, OFF_SLOT_STRIDE);
            long dataOffset = getLong(g, OFF_DATA_OFFSET);
            if (slotCount <= 0 || slotStride <= SLOT_HEADER_SIZE || dataOffset < GLOBAL_HEADER_SIZE) {
                throw new IOException("bad arena geometry: slots=" + slotCount
                        + " stride=" + slotStride + " dataOffset=" + dataOffset);
            }
            return new ShmArenaReader(arenaPath, ch, g, slotCount, slotStride, dataOffset);
        } catch (Throwable t) {
            ch.close();
            throw t;
        }
    }

    // ---- GlobalHeader 访问 ----
    // 实测（VarH 实验 + verify_shm）：byteBufferViewVarHandle 对 direct ByteBuffer 的
    // int 坐标单位是【字节】；getAcquire 强制 8 字节对齐（本布局全部 u64 字段天然对齐）。

    /** 当前发布的 slot 序号；NO_SLOT 表示尚无发布。load-acquire 保证看到发布序。 */
    public long activeSlotAcquire() {
        return (long) LONG_VIEW.getAcquire(global, OFF_ACTIVE_SLOT);
    }

    /** 发布纪元计数（每次发布 +1，与 slotHeader.epoch 配对校验）。 */
    public long publishEpochAcquire() {
        return (long) LONG_VIEW.getAcquire(global, OFF_PUBLISH_EPOCH);
    }

    public long serverPid() { return getLong(global, OFF_SERVER_PID); }
    public long heartbeatMs() { return getLong(global, OFF_HEARTBEAT); }
    public long slotCount() { return slotCount; }

    /** 本 arena 是否启用了 SPSC 命令环（cmdOffset>0）。 */
    public boolean commandsEnabled() { return getLong(global, OFF_CMD_OFFSET) > 0; }

    /**
     * 打开当前 active slot 对应的 Snapshot（含五层校验）。
     * epoch 不一致（正被重写/复用）时短暂重试；返回 null 表示尚未发布任何代。
     */
    public SnapshotReader openActive() throws IOException {
        for (int attempt = 0; attempt < MAX_EPOCH_RETRIES; attempt++) {
            long slot = activeSlotAcquire();
            long epoch = publishEpochAcquire();
            if (slot == NO_SLOT) return null;
            if (slot < 0 || slot >= slotCount) {
                throw new IOException("active slot out of range: " + slot);
            }
            long slotBase = dataOffset + slot * slotStride;
            ByteBuffer sh = channel.map(FileChannel.MapMode.READ_ONLY, slotBase, SLOT_HEADER_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN);
            long slotEpoch = getLong(sh, SLOFF_EPOCH);
            if (slotEpoch != epoch) {
                continue; // 发布中（读到旧 slot header）：重试
            }
            return openSlotChecked(slot, epoch);
        }
        throw new IOException("epoch check did not stabilize after " + MAX_EPOCH_RETRIES + " retries");
    }

    /**
     * 按 (slot, epoch) 精确打开历史代（ShmSnapshotSource 用）。
     * epoch 已变（slot 被复用）时抛 IOException——这是"旧来源不可再打开"的正确语义，
     * 而不是静默映射到新代数据（ABA 防线）。
     */
    public SnapshotReader openSlotChecked(long slot, long epoch) throws IOException {
        if (slot < 0 || slot >= slotCount) throw new IOException("slot out of range: " + slot);
        long slotBase = dataOffset + slot * slotStride;
        ByteBuffer sh = channel.map(FileChannel.MapMode.READ_ONLY, slotBase, SLOT_HEADER_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        long slotEpoch = getLong(sh, SLOFF_EPOCH);
        long snapshotId = getLong(sh, SLOFF_SNAPSHOT_ID);
        long dataSize = getLong(sh, SLOFF_DATA_SIZE);
        if (slotEpoch != epoch) {
            throw new IOException("slot " + slot + " was reused: expected epoch " + epoch
                    + " but found " + slotEpoch);
        }
        if (dataSize <= 0 || dataSize > slotStride - SLOT_HEADER_SIZE) {
            throw new IOException("slot " + slot + " bad dataSize " + dataSize);
        }
        // PIN：原子 +1 slot.refCount，Go 发布方保证不复用被 pin 的 slot。
        // 必须在 epoch 复核通过后 pin，随后再复核一次 epoch（防 pin 与 Go 发布竞态）。
        Runnable unpin = pin(slot);
        if (getLong(slotHeader(slot), SLOFF_EPOCH) != epoch) {
            unpin.run();
            throw new IOException("slot " + slot + " was reused during pin (epoch changed)");
        }
        // 独立 channel：SnapshotReader.close() 会关闭传入 channel，
        // 不能在 try-with-resources 中包裹它——否则返回的 Reader 持有已关闭 channel。
        FileChannel sch = FileChannel.open(path, StandardOpenOption.READ);
        SnapshotReader r;
        try {
            r = SnapshotReader.open(sch,
                    slotBase + SLOT_HEADER_SIZE, dataSize, path, SnapshotReader.defaultSegmentSize());
        } catch (Throwable t) {
            unpin.run();
            sch.close();
            throw t;
        }
        if (r.snapshotId != snapshotId) { // ABA/串包防线
            r.close();
            unpin.run();
            throw new IOException("snapshotId mismatch in slot " + slot
                    + ": header=" + Long.toUnsignedString(r.snapshotId)
                    + " slot=" + Long.toUnsignedString(snapshotId));
        }
        r.addCloseHook(unpin); // Reader 关闭时归还引用计数
        return r;
    }

    /** slot 引用计数 +1（跨进程原子），返回幂等的 unpin 句柄。 */
    private Runnable pin(long slot) {
        try (FileChannel rw = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer h = rw.map(FileChannel.MapMode.READ_WRITE,
                    dataOffset + slot * slotStride + SLOFF_REFCOUNT, 8).order(ByteOrder.LITTLE_ENDIAN);
            LONG_VIEW.getAndAdd(h, 0, 1L);
        } catch (IOException e) {
            throw new IllegalStateException("failed to pin slot " + slot, e);
        }
        java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (!released.compareAndSet(false, true)) return;
            try (FileChannel rw = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                ByteBuffer h = rw.map(FileChannel.MapMode.READ_WRITE,
                        dataOffset + slot * slotStride + SLOFF_REFCOUNT, 8).order(ByteOrder.LITTLE_ENDIAN);
                LONG_VIEW.getAndAdd(h, 0, -1L);
            } catch (IOException e) {
                throw new IllegalStateException("failed to unpin slot " + slot, e);
            }
        };
    }

    private ByteBuffer slotHeader(long slot) throws IOException {
        return channel.map(FileChannel.MapMode.READ_ONLY,
                dataOffset + slot * slotStride, SLOT_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** 读取 slot 声明的 snapshotId（不打开 Reader，用于生成 descriptor）。 */
    public long snapshotIdAt(long slot, long expectedEpoch) throws IOException {
        if (slot < 0 || slot >= slotCount) throw new IOException("slot out of range: " + slot);
        long slotBase = dataOffset + slot * slotStride;
        ByteBuffer sh = channel.map(FileChannel.MapMode.READ_ONLY, slotBase, SLOT_HEADER_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN);
        if (getLong(sh, SLOFF_EPOCH) != expectedEpoch) {
            throw new IOException("slot " + slot + " epoch changed (expected " + expectedEpoch + ")");
        }
        return getLong(sh, SLOFF_SNAPSHOT_ID);
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    /** byteBufferViewVarHandle 的 int 坐标是字节偏移（实验确认），直接换算。 */
    private static long getLong(ByteBuffer b, int byteOffset) {
        return (long) LONG_VIEW.get(b, byteOffset);
    }
}
