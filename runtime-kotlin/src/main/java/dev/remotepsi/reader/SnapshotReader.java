package dev.remotepsi.reader;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 只读映射 Go 发布的不可变 Snapshot。
 *
 * <p>映射对象是同一个文件的多个只读窗口，绝不修改内容；所有访问通过 64 位 offset，
 * 不假设 JVM 与 Go 的虚拟地址有任何关系。单个 MappedByteBuffer 不能映射超过
 * Integer.MAX_VALUE 字节，因此这里按 segmentSize 分段映射，从而支持总大小超过 2GB
 * 的 Snapshot（例如超大节点表）。
 */
public final class SnapshotReader implements AutoCloseable {
    public static final long MAGIC = 0x4953505200000001L; // ASCII "RPSI" little-endian
    public static final int PROTOCOL_VERSION = 2;
    public static final int HEADER_SIZE = 136; // v2：v1 的 120 + languageId(4)+parserVersion(4)+reserved(8)
    public static final int NODE_RECORD_SIZE = 64;
    // 语言身份（与 Go snapshot 包一致）：局部 typeId 只在同一 languageId 内有意义。
    public static final int LANGUAGE_ID_UNKNOWN = 0;
    public static final int LANGUAGE_ID_TOY = 1;
    public static final long INVALID_INDEX = 0xFFFFFFFFFFFFFFFFL;
    // NodeRecord.flags 位定义（与 Go snapshot 包一致）
    public static final int FLAG_LEAF = 1 << 0;
    public static final int FLAG_NAMED = 1 << 1;
    public static final int FLAG_REFERENCE = 1 << 2;

    /** 默认分段大小 1GiB，低于 MappedByteBuffer 的 2GiB 上限。 */
    public static final long DEFAULT_SEGMENT_SIZE = 1L << 30;
    /**
     * 系统属性 rpsi.mmap.segmentSize 可覆盖默认分段大小，便于用小文件验证跨段读取。
     * 合法范围：1..Integer.MAX_VALUE。
     */
    private static final long CONFIGURED_SEGMENT_SIZE = parseSegmentSize(
            System.getProperty("rpsi.mmap.segmentSize"));

    private final Path path;
    private final FileChannel channel;
    final long fileSize; // 包内可见：SnapshotValidator 校验用
    private final long segmentSize;
    private final List<MappedByteBuffer> segments;
    // 生命周期：close() 后置 false。PSI isValid() 依赖此标志判断快照是否仍存活。
    private volatile boolean alive = true;

    /** 快照是否仍存活（未关闭）。PSI 元素的 isValid() 以此为基础。 */
    public boolean isAlive() { return alive && channel.isOpen(); }

    // 惰性索引：nodeId(不透明位模式) -> 紧凑数组下标。
    // 用 Long 对象做 key，equals/hashCode 基于 64 位模式，天然规避 uint64/有符号 long 问题(R5)。
    private volatile Map<Long, Long> nodeIdIndex;
    // 惰性索引：按 startUtf16 排序的叶子区间，用于 findElementAt 二分。
    // leafStarts[i] 升序；leafEnds/leafIndex 与之平行。
    private volatile int[] leafStarts;
    private volatile int[] leafEnds;
    private volatile long[] leafIndex;

    // header 字段
    public final long sessionId, documentId, treeId, snapshotId, documentVersion;
    public final long rootNodeIndex, nodeTableOffset, nodeTableCount;
    public final long stringTableOffset, stringTableSize, sourceTextOffset, sourceTextSize, totalSize;
    public final int protocolVersion;
    public final int languageId, parserVersion;

    /** 边界校验失败的异常 */
    public static class InvalidSnapshotException extends RuntimeException {
        public InvalidSnapshotException(String m) { super(m); }
    }

    private SnapshotReader(Path path, FileChannel channel, long fileSize,
                           long segmentSize, List<MappedByteBuffer> segments) {
        this.path = path;
        this.channel = channel;
        this.fileSize = fileSize;
        this.segmentSize = segmentSize;
        this.segments = segments;
        // 解析 header。此时 totalSize 尚未赋值，使用只检查文件物理边界的 raw* 方法。
        long magic = rawLong(0);
        if (magic != MAGIC) throw new InvalidSnapshotException("bad magic: " + Long.toHexString(magic));
        this.protocolVersion = rawInt(8);
        if (protocolVersion != PROTOCOL_VERSION) throw new InvalidSnapshotException("unsupported protocol version: " + protocolVersion);
        int headerSize = rawInt(12);
        if (headerSize != HEADER_SIZE) throw new InvalidSnapshotException("bad header size: " + headerSize);
        this.sessionId = rawLong(16);
        this.documentId = rawLong(24);
        this.treeId = rawLong(32);
        this.snapshotId = rawLong(40);
        this.documentVersion = rawLong(48);
        this.rootNodeIndex = rawLong(56);
        this.nodeTableOffset = rawLong(64);
        this.nodeTableCount = rawLong(72);
        this.stringTableOffset = rawLong(80);
        this.stringTableSize = rawLong(88);
        this.sourceTextOffset = rawLong(96);
        this.sourceTextSize = rawLong(104);
        this.totalSize = rawLong(112);
        // v2 追加字段（offset 120/124/128）
        this.languageId = rawInt(120);
        this.parserVersion = rawInt(124);
        long reserved = rawLong(128);
        if (reserved != 0) throw new InvalidSnapshotException("reserved field must be 0: " + reserved);
        // 整改 P1-3：统一验证入口。Header/Section/Node/Tree/Text 五层校验，
        // 非法 Snapshot（溢出偏移/重复 nodeId/循环树/非法 UTF-8）在 PSI 使用前被拒绝。
        SnapshotValidator.validate(this);
    }

    /**
     * 轻量探针：只读 Snapshot 头部（magic + documentId 字段），不做 mmap/完整校验。
     * 用于「按 documentId 筛选快照目录里的目标文件」——避免为筛选而 open/校验每个候选。
     *
     * @return 快照的 documentId；magic 不符、文件过小或 IO 错误时返回 null（调用方应跳过该候选）。
     */
    public static Long peekDocumentId(Path path) {
        // header 前 32 字节已覆盖 magic(0..7) 与 documentId(24..31)。
        ByteBuffer buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            if (ch.size() < 32) return null;
            while (buf.hasRemaining() && ch.read(buf) >= 0) { /* 读到 32 字节或 EOF */ }
            if (buf.hasRemaining()) return null;
            if (buf.getLong(0) != MAGIC) return null;
            return buf.getLong(24);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 在目录中查找属于 documentId 的最新 snapshot-&lt;N&gt;.bin（N 最大者）。
     * 先用 {@link #peekDocumentId} 按 header 过滤同文档候选，再按文件名序号取最大——
     * 避免「目录全局最新文件属于别的文档」时误判本文档无快照（评审 P1-1）。
     *
     * @return 匹配的最新快照路径；无匹配或 IO 错误返回 null。
     */
    public static Path latestFor(Path dir, long documentId) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().matches("snapshot-\\d+\\.bin"))
                    .filter(p -> {
                        Long doc = peekDocumentId(p);
                        return doc != null && doc.longValue() == documentId;
                    })
                    .max(Comparator.comparingLong(p -> {
                        String n = p.getFileName().toString();
                        try {
                            return Long.parseLong(n.substring("snapshot-".length(), n.length() - 4));
                        } catch (NumberFormatException e) {
                            return Long.MIN_VALUE;
                        }
                    }))
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** 打开并校验一个 Snapshot；只读分段映射。 */
    public static SnapshotReader open(Path path) throws IOException {
        return open(path, CONFIGURED_SEGMENT_SIZE);
    }

    /**
     * 打开并校验一个 Snapshot，显式指定分段大小。
     * 分段大小只影响 Java 侧映射窗口，不改变 ABI 与磁盘布局。
     */
    public static SnapshotReader open(Path path, long segmentSize) throws IOException {
        if (segmentSize <= 0 || segmentSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("segmentSize out of range: " + segmentSize);
        }
        FileChannel ch = FileChannel.open(path, StandardOpenOption.READ);
        try {
            long size = ch.size();
            if (size < HEADER_SIZE) {
                ch.close();
                throw new InvalidSnapshotException("file too small: " + size);
            }
            List<MappedByteBuffer> segs = mapSegments(ch, 0, size, segmentSize);
            return new SnapshotReader(path, ch, size, segmentSize, segs);
        } catch (Throwable t) {
            ch.close();
            throw t;
        }
    }

    /**
     * 从已打开的只读 FileChannel 的 [offset, offset+size) 区间打开 Snapshot。
     * SharedMemory Core（Phase 10）用：arena 文件的一个 slot 区间即一个 Snapshot。
     * channel 生命周期归调用方（arena reader）管理；此处只做映射与校验。
     */
    public static SnapshotReader open(FileChannel ch, long offset, long size,
                                      Path label, long segmentSize) throws IOException {
        if (segmentSize <= 0 || segmentSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("segmentSize out of range: " + segmentSize);
        }
        if (size < HEADER_SIZE) {
            throw new InvalidSnapshotException("region too small: " + size);
        }
        List<MappedByteBuffer> segs = mapSegments(ch, offset, size, segmentSize);
        return new SnapshotReader(label, ch, size, segmentSize, segs);
    }

    private static List<MappedByteBuffer> mapSegments(FileChannel ch, long baseOffset, long size, long segmentSize)
            throws IOException {
        List<MappedByteBuffer> out = new ArrayList<>();
        for (long off = 0; off < size; off += segmentSize) {
            long len = Math.min(segmentSize, size - off);
            MappedByteBuffer b = ch.map(FileChannel.MapMode.READ_ONLY, baseOffset + off, len);
            b.order(ByteOrder.LITTLE_ENDIAN);
            out.add(b);
        }
        return out;
    }

    private static long parseSegmentSize(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_SEGMENT_SIZE;
        try {
            long v = Long.parseLong(raw.trim());
            if (v <= 0 || v > Integer.MAX_VALUE) return DEFAULT_SEGMENT_SIZE;
            return v;
        } catch (NumberFormatException e) {
            return DEFAULT_SEGMENT_SIZE;
        }
    }

    /** 实际使用的分段大小（字节）。 */
    public long segmentSize() { return segmentSize; }

    /** 默认分段大小（尊重 rpsi.mmap.segmentSize 系统属性），供 SharedMemory Core 等调用方使用。 */
    public static long defaultSegmentSize() { return CONFIGURED_SEGMENT_SIZE; }

    /** 实际映射出的只读窗口数量。 */
    public int segmentCount() { return segments.size(); }

    /** Snapshot 文件大小（应与 header.totalSize 一致）。 */
    public long fileSize() { return fileSize; }

    // ---- 分段随机访问层：所有上层 getter 只依赖这里的 read* 方法 ----

    private void checkRawRange(long off, int len) {
        if (off < 0 || len < 0 || off > fileSize || len > fileSize - off) {
            throw new InvalidSnapshotException("read out of bounds @ " + off + " len=" + len);
        }
    }

    private int segmentIndex(long off) {
        return Math.toIntExact(off / segmentSize);
    }

    private long segmentBase(int index) {
        return (long) index * segmentSize;
    }

    private int segmentOffset(long off) {
        return (int) (off - segmentBase(segmentIndex(off)));
    }

    private byte rawByte(long off) {
        checkRawRange(off, 1);
        MappedByteBuffer b = segments.get(segmentIndex(off));
        return b.get(segmentOffset(off));
    }

    private int rawInt(long off) {
        checkRawRange(off, 4);
        int idx = segmentIndex(off);
        MappedByteBuffer b = segments.get(idx);
        int o = segmentOffset(off);
        if (o + 4 <= b.limit()) return b.getInt(o);
        return (rawByte(off) & 0xFF)
                | ((rawByte(off + 1) & 0xFF) << 8)
                | ((rawByte(off + 2) & 0xFF) << 16)
                | ((rawByte(off + 3) & 0xFF) << 24);
    }

    private long rawLong(long off) {
        checkRawRange(off, 8);
        int idx = segmentIndex(off);
        MappedByteBuffer b = segments.get(idx);
        int o = segmentOffset(off);
        if (o + 8 <= b.limit()) return b.getLong(o);
        return (rawByte(off) & 0xFFL)
                | ((rawByte(off + 1) & 0xFFL) << 8)
                | ((rawByte(off + 2) & 0xFFL) << 16)
                | ((rawByte(off + 3) & 0xFFL) << 24)
                | ((rawByte(off + 4) & 0xFFL) << 32)
                | ((rawByte(off + 5) & 0xFFL) << 40)
                | ((rawByte(off + 6) & 0xFFL) << 48)
                | ((rawByte(off + 7) & 0xFFL) << 56);
    }

    private byte[] readBytes(long off, int len) {
        checkRawRange(off, len);
        byte[] out = new byte[len];
        int done = 0;
        while (done < len) {
            long pos = off + done;
            int idx = segmentIndex(pos);
            MappedByteBuffer b = segments.get(idx);
            int o = segmentOffset(pos);
            int chunk = Math.min(len - done, b.limit() - o);
            ByteBuffer dup = b.duplicate();
            dup.position(o);
            dup.get(out, done, chunk);
            done += chunk;
        }
        return out;
    }

    /** 包内只读访问（SnapshotValidator 校验用）。 */
    byte[] readBytesPublic(long off, int len) { return readBytes(off, len); }

    // 注意：边界检查必须惰性拼接错误消息。写成 check(cond, "..." + off) 会让 Java
    // 每次调用都 eager 构造字符串（即使从未越界），在批量遍历热路径上产生海量短命
    // StringBuilder/String。与 checkRawRange 保持一致——只在真正越界时拼接。
    private long readLong(long off) {
        if (off < 0 || off + 8 > totalSize) {
            throw new InvalidSnapshotException("long read OOB @ " + off);
        }
        return rawLong(off);
    }

    private int readInt(long off) {
        if (off < 0 || off + 4 > totalSize) {
            throw new InvalidSnapshotException("int read OOB @ " + off);
        }
        return rawInt(off);
    }

    private static void check(boolean cond, String msg) { if (!cond) throw new InvalidSnapshotException(msg); }

    /** 节点视图：只保存 index，getter 时按需读，不复制整节点 */
    public static final class NodeView {
        private final SnapshotReader s;
        private final long index;
        NodeView(SnapshotReader s, long index) { this.s = s; this.index = index; }
        public long index() { return index; }
        public long nodeId() { return s.readLong(s.nodeTableOffset + index * NODE_RECORD_SIZE + 0); }
        public int typeId() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 8); }
        public int flags() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 12); }
        public long parentIndex() { return s.readLong(s.nodeTableOffset + index * NODE_RECORD_SIZE + 16); }
        public long firstChildIndex() { return s.readLong(s.nodeTableOffset + index * NODE_RECORD_SIZE + 24); }
        public long nextSiblingIndex() { return s.readLong(s.nodeTableOffset + index * NODE_RECORD_SIZE + 32); }
        public int startUtf16() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 40); }
        public int endUtf16() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 44); }
        public int startByte() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 48); }
        public int endByte() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 52); }
        public int nameOffset() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 56); }
        public int nameLength() { return s.readInt(s.nodeTableOffset + index * NODE_RECORD_SIZE + 60); }
        public String name() {
            int off = nameOffset(), len = nameLength();
            if (len == 0) return "";
            check(off >= 0 && len >= 0 && (long) off + len <= s.stringTableSize, "name out of bounds");
            byte[] b = s.readBytes(s.stringTableOffset + off, len);
            return new String(b, StandardCharsets.UTF_8);
        }
        public boolean isValid() {
            // 整改 A8（旧实现恒真，笔误级缺陷）：
            // 基础合法性 = 未关闭 + 索引在界内 + 非自引用父节点。
            // 深度校验由 open() 时的 SnapshotValidator 统一负责。
            if (!s.isAlive()) return false;
            if (index < 0 || index >= s.nodeTableCount) return false;
            long p = parentIndex();
            return p == INVALID_INDEX || (p != index && p >= 0 && p < s.nodeTableCount);
        }
    }

    public NodeView nodeAt(long index) {
        if (index < 0 || index >= nodeTableCount) {
            throw new InvalidSnapshotException("node index out of bounds: " + index);
        }
        return new NodeView(this, index);
    }

    // ---- 热路径直读（低分配建树用）----
    // NodeView 每次 nodeAt() 都 new 一个对象；批量遍历场景（Snapshot → Native AST）
    // 每节点都会分配一个短命 NodeView。以下方法直接读 mmap，零对象分配，语义与
    // NodeView 同名 getter 完全一致。调用方负责 index 边界（越界会读到相邻记录）。

    /** 与 NodeView.isValid() 同语义，但不分配 NodeView。 */
    public boolean validAt(long index) {
        if (!isAlive()) return false;
        if (index < 0 || index >= nodeTableCount) return false;
        long p = readLong(nodeTableOffset + index * NODE_RECORD_SIZE + 16);
        return p == INVALID_INDEX || (p != index && p >= 0 && p < nodeTableCount);
    }

    public int typeIdAt(long index) { return readInt(nodeTableOffset + index * NODE_RECORD_SIZE + 8); }
    public int flagsAt(long index) { return readInt(nodeTableOffset + index * NODE_RECORD_SIZE + 12); }
    public long firstChildAt(long index) { return readLong(nodeTableOffset + index * NODE_RECORD_SIZE + 24); }
    public long nextSiblingAt(long index) { return readLong(nodeTableOffset + index * NODE_RECORD_SIZE + 32); }
    public int startUtf16At(long index) { return readInt(nodeTableOffset + index * NODE_RECORD_SIZE + 40); }
    public int endUtf16At(long index) { return readInt(nodeTableOffset + index * NODE_RECORD_SIZE + 44); }

    public NodeView root() { return nodeAt(rootNodeIndex); }

    public List<NodeView> children(long index) {
        List<NodeView> out = new ArrayList<>();
        long c = nodeAt(index).firstChildIndex();
        while (c != INVALID_INDEX) {
            out.add(nodeAt(c));
            c = nodeAt(c).nextSiblingIndex();
        }
        return out;
    }

    /**
     * 按 nodeId 查询节点，O(1)。nodeId 是不透明位模式，禁止数值比较。
     * 索引惰性构建：第一次调用 O(n) 建表，之后每次 O(1)。
     *
     * @return 对应节点；不存在返回 null
     */
    public NodeView getNode(long nodeId) {
        long idx = indexOf(nodeId);
        return idx == INVALID_INDEX ? null : nodeAt(idx);
    }

    /** 按 nodeId 查询紧凑数组下标，O(1)；不存在返回 INVALID_INDEX。 */
    public long indexOf(long nodeId) {
        Map<Long, Long> idx = nodeIdIndex;
        if (idx == null) {
            synchronized (this) {
                idx = nodeIdIndex;
                if (idx == null) {
                    idx = buildNodeIdIndex();
                    nodeIdIndex = idx;
                }
            }
        }
        Long found = idx.get(nodeId);
        return found == null ? INVALID_INDEX : found;
    }

    private Map<Long, Long> buildNodeIdIndex() {
        long cap = Math.min(Math.max(nodeTableCount, 1L), 1L << 29);
        Map<Long, Long> m = new HashMap<>((int) cap);
        for (long i = 0; i < nodeTableCount; i++) {
            long id = readLong(nodeTableOffset + i * NODE_RECORD_SIZE + 0);
            m.put(id, i); // Long 包装类的 equals/hashCode 基于 64 位模式，无符号安全
        }
        return m;
    }

    /**
     * 查找覆盖 offset（UTF-16 code unit）的最深叶子节点，对应 PsiFile.findElementAt。
     * 实现：惰性构建按 startUtf16 升序的叶子区间数组，二分定位。O(log n)。
     *
     * <p>只纳入 FLAG_LEAF 节点，避免把包含 offset 的祖先节点误判为结果。
     * 区间为半开 [start, end)；落在叶子间隙返回 null。
     */
    public NodeView findElementAt(int offsetUtf16) {
        ensureLeafIndex();
        int[] starts = leafStarts, ends = leafEnds;
        long[] idxs = leafIndex;
        // 二分找最后一个 start <= offset 的叶子
        int lo = 0, hi = starts.length - 1, pos = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (starts[mid] <= offsetUtf16) {
                pos = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (pos < 0) return null;
        if (offsetUtf16 < ends[pos]) return nodeAt(idxs[pos]);
        return null; // 落在叶子间隙
    }

    private void ensureLeafIndex() {
        if (leafStarts != null) return;
        synchronized (this) {
            if (leafStarts != null) return;
            // 第一遍：统计叶子数量
            long leafCount = 0;
            for (long i = 0; i < nodeTableCount; i++) {
                long base = nodeTableOffset + i * NODE_RECORD_SIZE;
                int flags = readInt(base + 12);
                if ((flags & FLAG_LEAF) == 0) continue;
                leafCount++;
            }
            check(leafCount <= Integer.MAX_VALUE, "too many leaf nodes: " + leafCount);
            int[] starts = new int[(int) leafCount];
            int[] ends = new int[(int) leafCount];
            long[] idxs = new long[(int) leafCount];
            int k = 0;
            for (long i = 0; i < nodeTableCount; i++) {
                long base = nodeTableOffset + i * NODE_RECORD_SIZE;
                int flags = readInt(base + 12);
                if ((flags & FLAG_LEAF) == 0) continue;
                starts[k] = readInt(base + 40);
                ends[k] = readInt(base + 44);
                idxs[k] = i;
                k++;
            }
            // 按 startUtf16 升序排序（区间不重叠，故仅按 start 即可）；同步排序平行数组
            Integer[] order = new Integer[starts.length];
            for (int i = 0; i < order.length; i++) order[i] = i;
            final int[] s = starts, e = ends;
            java.util.Arrays.sort(order, (a, b) -> Integer.compare(s[a], s[b]));
            int[] ss = new int[starts.length], ee = new int[ends.length];
            long[] ii = new long[idxs.length];
            for (int i = 0; i < order.length; i++) {
                ss[i] = starts[order[i]];
                ee[i] = ends[order[i]];
                ii[i] = idxs[order[i]];
            }
            leafStarts = ss;
            leafEnds = ee;
            leafIndex = ii;
        }
    }

    /** 从 UTF-8 源文本片段解码字符串 */
    public String textOf(NodeView n) {
        int b = n.startByte(), e = n.endByte();
        check(b >= 0 && e >= b && e <= sourceTextSize, "text range OOB");
        byte[] bytes = readBytes(sourceTextOffset + b, e - b);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    public String sourceText() {
        check(sourceTextSize <= Integer.MAX_VALUE, "source text too large for Java String");
        byte[] bytes = readBytes(sourceTextOffset, (int) sourceTextSize);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * 独立计算 UTF-16 code unit 偏移（不信任 Go 写入的值），用于交叉验证。
     */
    public int utf16OffsetAt(int byteOffset) {
        check(sourceTextSize <= Integer.MAX_VALUE, "source text too large for Java String");
        byte[] src = readBytes(sourceTextOffset, (int) sourceTextSize);
        int units = 0, i = 0;
        while (i < byteOffset && i < src.length) {
            int c = src[i] & 0xFF;
            int step;
            if (c < 0x80) step = 1;
            else if ((c & 0xE0) == 0xC0) step = 2;
            else if ((c & 0xF0) == 0xE0) step = 3;
            else if ((c & 0xF8) == 0xF0) step = 4;
            else step = 1;
            units += (step == 4) ? 2 : 1; // surrogate pair
            i += step;
        }
        return units;
    }

    /** 关闭钩子（SharedMemory Core 用来归还 slot 引用计数；常规文件 Snapshot 无钩子）。 */
    private final java.util.List<Runnable> closeHooks = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 注册关闭钩子；重复 close 时只触发一次。 */
    public void addCloseHook(Runnable hook) {
        if (!alive) throw new IllegalStateException("reader already closed");
        closeHooks.add(hook);
    }

    @Override
    public void close() throws IOException {
        if (!alive) return;
        alive = false;
        channel.close();
        for (Runnable hook : closeHooks) {
            try { hook.run(); } catch (RuntimeException ignored) { /* 钩子失败不影响 close */ }
        }
    }
}
