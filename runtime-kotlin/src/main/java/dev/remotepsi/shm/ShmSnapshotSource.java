package dev.remotepsi.shm;

import dev.remotepsi.reader.SnapshotReader;
import dev.remotepsi.runtime.SnapshotSource;

import java.io.IOException;
import java.nio.file.Path;

/**
 * 共享内存快照来源：把 (arena path, slot, epoch, snapshotId) 身份打包，
 * 交给 RemotePsiSession 使用。
 *
 * <p>epoch 复核：slot 被轮转复用后历史来源立即失效（抛 IOException），
 * 绝不静默映射到新代数据——这是 ABA 防线（docs/11 §3）。
 */
public final class ShmSnapshotSource implements SnapshotSource {
    public final Path arena;
    public final long slot;
    public final long epoch;
    public final long snapshotId;

    public ShmSnapshotSource(Path arena, long slot, long epoch, long snapshotId) {
        this.arena = arena;
        this.slot = slot;
        this.epoch = epoch;
        this.snapshotId = snapshotId;
    }

    @Override
    public SnapshotReader open() throws IOException {
        try (ShmArenaReader r = ShmArenaReader.open(arena)) {
            SnapshotReader reader = r.openSlotChecked(slot, epoch);
            if (reader.snapshotId != snapshotId) {
                reader.close();
                throw new IOException("snapshotId mismatch: expected "
                        + Long.toUnsignedString(snapshotId) + " got "
                        + Long.toUnsignedString(reader.snapshotId));
            }
            return reader;
        }
    }

    @Override
    public String describe() {
        return "shm:" + arena + "#slot" + slot + "@epoch" + epoch
                + "/snap" + Long.toUnsignedString(snapshotId);
    }
}
