package dev.remotepsi.runtime;

import dev.remotepsi.reader.SnapshotReader;

import java.io.IOException;

/**
 * 快照来源抽象（Phase 10 第二阶段）：把"快照从哪来"与状态机解耦。
 *
 * <p>两类实现：
 * <ul>
 *   <li>{@code RuntimeSupport.FileSnapshotSource}：文件 transport（既有路径）。</li>
 *   <li>{@code dev.remotepsi.shm.ShmSnapshotSource}：共享内存 arena slot
 *       （新 transport；open() 时对 slot epoch + snapshotId 做身份复核，
 *       映射完成后 Reader 持有独立 channel，slot 随后被复用也不影响当前代）。</li>
 * </ul>
 *
 * <p>关键契约：{@link #open()} 必须返回可独立 {@code close()} 的 Reader；
 * 调用方（RemotePsiSession）只保存 Reader，不长期持有 Source。
 */
public interface SnapshotSource {
    /** 打开并完成五层校验的快照 Reader。 */
    SnapshotReader open() throws IOException;

    /** 来源描述（用于过期结果诊断与可重复性断言）。 */
    String describe();
}
