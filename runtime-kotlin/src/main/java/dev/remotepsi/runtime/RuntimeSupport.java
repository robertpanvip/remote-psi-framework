package dev.remotepsi.runtime;

import dev.remotepsi.reader.SnapshotReader;

import java.io.IOException;
import java.nio.file.Path;

/** Runtime SPI 的数据载体。全部字段不可变。 */
public final class RuntimeSupport {
    private RuntimeSupport() {}

    /** 一次 Snapshot 发布结果：与 Snapshot Header 交叉可验证。 */
    public static final class SnapshotDescriptor {
        public final long documentId;
        public final long treeId;
        public final long documentVersion;
        public final long snapshotId;
        public final Path snapshotPath;
        /** 可选：快照来源（shm transport 用；null = 走 snapshotPath 文件）。 */
        public final SnapshotSource source;

        public SnapshotDescriptor(long documentId, long treeId, long documentVersion,
                                  long snapshotId, Path snapshotPath) {
            this(documentId, treeId, documentVersion, snapshotId, snapshotPath, null);
        }

        public SnapshotDescriptor(long documentId, long treeId, long documentVersion,
                                  long snapshotId, Path snapshotPath, SnapshotSource source) {
            this.documentId = documentId;
            this.treeId = treeId;
            this.documentVersion = documentVersion;
            this.snapshotId = snapshotId;
            this.snapshotPath = snapshotPath;
            this.source = source;
        }

        @Override public String toString() {
            return "SnapshotDescriptor{doc=" + documentId + ", dv=" + documentVersion
                    + ", snap=" + snapshotId + ", path=" + snapshotPath
                    + ", source=" + (source == null ? "file" : source.describe()) + "}";
        }
    }

    /** 文件 transport 的快照来源。 */
    public static final class FileSnapshotSource implements SnapshotSource {
        public final Path path;
        public FileSnapshotSource(Path path) { this.path = path; }
        @Override public SnapshotReader open() throws IOException { return SnapshotReader.open(path); }
        @Override public String describe() { return path.toString(); }
    }

    /** UTF-16 区间文本编辑（与 IntelliJ Document / 协议 v2 一致）。 */
    public static final class RemoteTextEdit {
        public final int startUtf16;
        public final int endUtf16;
        public final String replacement;

        public RemoteTextEdit(int startUtf16, int endUtf16, String replacement) {
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
            this.replacement = replacement;
        }
    }
}
