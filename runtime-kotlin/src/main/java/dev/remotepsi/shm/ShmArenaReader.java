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

    // ---- slotHeader 布局（slot 区间内字节偏移）----
    public static final int SLOT_HEADER_SIZE = 64;
    static final int SLOFF_EPOCH = 0;
    static final int SLOFF_SNAPSHOT_ID = 8;
    static final int SLOFF_DATA_SIZE = 16;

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
            long snapshotId = getLong(sh, SLOFF_SNAPSHOT_ID);
            long dataSize = getLong(sh, SLOFF_DATA_SIZE);
            if (slotEpoch != epoch || dataSize <= 0 || dataSize > slotStride - SLOT_HEADER_SIZE) {
                continue; // 发布中（读到旧 slot header 或未完成写入）：重试
            }
            // 独立短命 channel：SnapshotReader.close() 会关闭它传入的 channel，
            // 不能共享本 reader 的 arena channel（否则下一代读取直接 ClosedChannelException）。
            try (FileChannel sch = FileChannel.open(path, StandardOpenOption.READ)) {
                SnapshotReader r = SnapshotReader.open(sch,
                        slotBase + SLOT_HEADER_SIZE, dataSize, path, SnapshotReader.defaultSegmentSize());
                // 身份复核：映射到的 snapshotId 必须等于 slotHeader 声明值（ABA/复用防线）
                if (r.snapshotId != snapshotId) {
                    r.close();
                    continue;
                }
                return r;
            }
        }
        throw new IOException("epoch check did not stabilize after " + MAX_EPOCH_RETRIES + " retries");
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
