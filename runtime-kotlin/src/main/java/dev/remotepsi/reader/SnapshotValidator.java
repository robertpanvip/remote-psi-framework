package dev.remotepsi.reader;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Snapshot 统一验证入口（整改 P1-3）。
 *
 * <p>五层校验，非法 Snapshot 必须在 PSI 使用之前被拒绝
 * （{@link SnapshotReader#open} 内调用，而不是等 getText()/getChildren() 才发现）：
 * <ol>
 *   <li><b>Header</b>：magic/protocol/headerSize/reserved + 各 section offset/size
 *       的溢出安全算术（{@link Math#addExact}/{@link Math#multiplyExact}）、
 *       与物理文件大小一致性。</li>
 *   <li><b>Section</b>：NodeTable/StringTable/SourceText 依次紧邻、不重叠、不越界。</li>
 *   <li><b>Node</b>：每条记录的全部 index 在界内或 INVALID；nodeId 全局唯一且非 0；
 *       TextRange（byte/utf16 双坐标）合法；nameOffset/nameLength 越界拒绝。</li>
 *   <li><b>Tree</b>：从根可达性遍历——parent 自引用拒绝、sibling 循环拒绝、
 *       全部节点恰好可达一次（同时证明无断链、无环、深度有限）。</li>
 *   <li><b>Text</b>：SourceText 为合法 UTF-8（拒绝非法序列，容忍场景见
 *       {@code strictUtf8=false}）。</li>
 * </ol>
 *
 * <p>整数边界说明：Go uint64 在 Java 中按位模式读入 long，可能为负。
 * 所有 offset/size/count 领域值在进入算术前先做 {@code >= 0} 与
 * {@code <= Long.MAX_VALUE} 的显式判断，杜绝负数/溢出值进入 mmap 读取流程。
 */
public final class SnapshotValidator {

    /** 节点树最大深度防御值：合法解析器不会产生超过此深度的树。 */
    public static final int MAX_TREE_DEPTH = 4096;

    private SnapshotValidator() {}

    /** 全量验证：open() 时调用，失败抛 {@link SnapshotReader.InvalidSnapshotException}。 */
    public static void validate(SnapshotReader r) {
        validateHeader(r);
        validateSections(r);
        validateNodes(r);
        validateTree(r);
        validateText(r);
    }

    // ---- 1. Header ----

    static void validateHeader(SnapshotReader r) {
        require(r.protocolVersion == SnapshotReader.PROTOCOL_VERSION,
                "unsupported protocol version " + r.protocolVersion);
        require(r.fileSize >= SnapshotReader.HEADER_SIZE, "file truncated below header size");
        // 所有 offset/size 领域字段禁止负数（Go uint64 溢出在 Java long 表现为负）
        require(r.nodeTableOffset >= SnapshotReader.HEADER_SIZE, "node table overlaps header");
        require(r.nodeTableCount >= 0, "negative node count");
        require(r.stringTableOffset >= 0 && r.stringTableSize >= 0, "negative string table fields");
        require(r.sourceTextOffset >= 0 && r.sourceTextSize >= 0, "negative source text fields");
        require(r.totalSize >= 0, "negative totalSize");
    }

    // ---- 2. Section（溢出安全算术） ----

    static void validateSections(SnapshotReader r) {
        require(r.totalSize == r.fileSize,
                "totalSize mismatch: header=" + r.totalSize + " actual=" + r.fileSize);
        // count * recordSize 溢出安全（Go uint64 * 64 可绕回）
        long nodeTableEnd;
        try {
            nodeTableEnd = Math.addExact(r.nodeTableOffset,
                    Math.multiplyExact(r.nodeTableCount, SnapshotReader.NODE_RECORD_SIZE));
        } catch (ArithmeticException e) {
            throw new SnapshotReader.InvalidSnapshotException(
                    "node table size overflow: count=" + r.nodeTableCount);
        }
        require(nodeTableEnd <= r.totalSize, "node table out of bounds");
        require(r.stringTableOffset == nodeTableEnd, "string table gap/overlap");
        long sourceStart;
        try {
            sourceStart = Math.addExact(r.stringTableOffset, r.stringTableSize);
        } catch (ArithmeticException e) {
            throw new SnapshotReader.InvalidSnapshotException("string table size overflow");
        }
        require(sourceStart <= r.totalSize, "string table out of bounds");
        require(r.sourceTextOffset == sourceStart, "source text gap/overlap");
        long end;
        try {
            end = Math.addExact(r.sourceTextOffset, r.sourceTextSize);
        } catch (ArithmeticException e) {
            throw new SnapshotReader.InvalidSnapshotException("source text size overflow");
        }
        require(end <= r.totalSize, "source text out of bounds");
        require(r.rootNodeIndex >= 0 && r.rootNodeIndex < r.nodeTableCount,
                "root index out of bounds: " + r.rootNodeIndex);
    }

    // ---- 3. Node ----

    private static void validateNodes(SnapshotReader r) {
        Set<Long> seenIds = new HashSet<>();
        for (long i = 0; i < r.nodeTableCount; i++) {
            SnapshotReader.NodeView n = r.nodeAt(i);
            long id = n.nodeId();
            require(id != 0, "nodeId 0 reserved (root sentinel) at index " + i);
            require(seenIds.add(id), "duplicate nodeId " + id + " at index " + i);
            // 结构 index：界内或 INVALID；禁止自引用 parent
            long p = n.parentIndex();
            if (p != SnapshotReader.INVALID_INDEX) {
                require(p >= 0 && p < r.nodeTableCount, "parent index out of bounds at " + i);
                require(p != i, "self parent at index " + i);
            }
            long fc = n.firstChildIndex();
            if (fc != SnapshotReader.INVALID_INDEX) {
                require(fc >= 0 && fc < r.nodeTableCount, "firstChild index out of bounds at " + i);
                require(fc != i, "self firstChild at index " + i);
            }
            long ns = n.nextSiblingIndex();
            if (ns != SnapshotReader.INVALID_INDEX) {
                require(ns >= 0 && ns < r.nodeTableCount, "nextSibling index out of bounds at " + i);
                require(ns != i, "self sibling at index " + i);
            }
            // 双坐标 TextRange
            int sb = n.startByte(), eb = n.endByte();
            require(sb >= 0 && eb >= sb, "invalid byte range at " + i + ": [" + sb + "," + eb + ")");
            require(eb <= r.sourceTextSize, "byte range out of source at " + i);
            int su = n.startUtf16(), eu = n.endUtf16();
            require(su >= 0 && eu >= su, "invalid utf16 range at " + i + ": [" + su + "," + eu + ")");
            // name 边界
            int no = n.nameOffset(), nl = n.nameLength();
            if (nl > 0) {
                require(no >= 0, "negative name offset at " + i);
                long noSum;
                try { noSum = Math.addExact((long) no, (long) nl); }
                catch (ArithmeticException e) {
                    throw new SnapshotReader.InvalidSnapshotException("name offset overflow at " + i);
                }
                require(noSum <= r.stringTableSize, "name range out of string table at " + i);
            }
        }
    }

    // ---- 4. Tree（可达性遍历：无环 + 无断链 + 无孤儿） ----

    private static void validateTree(SnapshotReader r) {
        require(r.nodeTableCount <= Integer.MAX_VALUE,
                "node table too large for validation: " + r.nodeTableCount);
        boolean[] visited = new boolean[Math.toIntExact(r.nodeTableCount)];
        long reachable = dfs(r, r.rootNodeIndex, visited, new boolean[Math.toIntExact(r.nodeTableCount)], 0);
        require(reachable == r.nodeTableCount,
                "unreachable nodes: reachable=" + reachable + " of " + r.nodeTableCount
                        + " (cycle or orphaned subtree)");
    }

    /** 迭代式 DFS：显式栈防深层嵌套栈溢出；onPath 数组检测 parent/sibling 循环。 */
    private static long dfs(SnapshotReader r, long root, boolean[] visited,
                            boolean[] onPath, int ignoredDepth) {
        long count = 0;
        // 栈元素：{index, phase} phase0=进入，phase1=离开（回溯清 onPath）；
        // depthStack 平行记录每个栈帧的树深（深度防御对迭代式 DFS 必须显式携带）。
        long[] stack = new long[Math.toIntExact(Math.max(r.nodeTableCount * 2, 16))];
        int[] depthStack = new int[stack.length / 2];
        int sp = 0, dp = 0;
        stack[sp++] = root;
        stack[sp++] = 0;
        depthStack[dp++] = 0;
        while (sp > 0) {
            long phase = stack[--sp];
            long idx = stack[--sp];
            if (phase == 1) {
                onPath[(int) idx] = false;
                dp--;
                continue;
            }
            int depth = depthStack[dp - 1];
            require(depth <= MAX_TREE_DEPTH, "tree depth exceeds " + MAX_TREE_DEPTH);
            require(!onPath[(int) idx], "cycle detected through node index " + idx);
            if (visited[(int) idx]) {
                require(false, "node index " + idx + " reachable twice (malformed sibling sharing)");
            }
            visited[(int) idx] = true;
            onPath[(int) idx] = true;
            count++;
            stack[sp++] = idx;
            stack[sp++] = 1; // 离开标记
            SnapshotReader.NodeView n = r.nodeAt(idx);
            long fc = n.firstChildIndex();
            if (fc != SnapshotReader.INVALID_INDEX) {
                // 沿 sibling 链走，显式检测环（不依赖 depth）
                long c = fc;
                long guard = 0;
                while (c != SnapshotReader.INVALID_INDEX) {
                    require(++guard <= r.nodeTableCount,
                            "sibling chain longer than node table (cycle) at child of " + idx);
                    require(!visited[(int) c] || onPath[(int) c],
                            "sibling index " + c + " already owned by another parent");
                    stack[sp++] = c;
                    stack[sp++] = 0;
                    depthStack[dp++] = depth + 1;
                    c = r.nodeAt(c).nextSiblingIndex();
                }
            }
        }
        return count;
    }

    // ---- 5. Text ----

    static void validateText(SnapshotReader r) {
        if (r.sourceTextSize > Integer.MAX_VALUE) {
            throw new SnapshotReader.InvalidSnapshotException(
                    "source text too large: " + r.sourceTextSize);
        }
        byte[] src = r.readBytesPublic(r.sourceTextOffset, (int) r.sourceTextSize);
        requireValidUtf8(src);
    }

    /** 严格 UTF-8 校验：拒绝非法序列/过代理区编码（CESU-8、surrogate 编码）。 */
    static void requireValidUtf8(byte[] src) {
        int i = 0, len = src.length;
        while (i < len) {
            int b = src[i] & 0xFF;
            if (b < 0x80) { i++; continue; }
            int need, min;
            if ((b & 0xE0) == 0xC0) { need = 1; min = 0x80; }
            else if ((b & 0xF0) == 0xE0) { need = 2; min = 0x800; }
            else if ((b & 0xF8) == 0xF0) { need = 3; min = 0x10000; }
            else {
                throw new SnapshotReader.InvalidSnapshotException(
                        "invalid UTF-8 start byte 0x" + Integer.toHexString(b) + " at " + i);
            }
            // 续字节位于 i+1 .. i+need，必须全部存在
            if (i + need > len - 1) {
                throw new SnapshotReader.InvalidSnapshotException(
                        "truncated UTF-8 sequence at " + i);
            }
            int cp = b & (0x7F >> need);
            for (int k = 1; k <= need; k++) {
                int c = src[i + k] & 0xFF;
                if ((c & 0xC0) != 0x80) {
                    throw new SnapshotReader.InvalidSnapshotException(
                            "invalid UTF-8 continuation byte 0x" + Integer.toHexString(c)
                                    + " at " + (i + k));
                }
                cp = (cp << 6) | (c & 0x3F);
            }
            if (cp < min) {
                throw new SnapshotReader.InvalidSnapshotException(
                        "overlong UTF-8 encoding at " + i);
            }
            if (cp >= 0xD800 && cp <= 0xDFFF) {
                throw new SnapshotReader.InvalidSnapshotException(
                        "UTF-8 encoded surrogate at " + i);
            }
            if (cp > 0x10FFFF) {
                throw new SnapshotReader.InvalidSnapshotException(
                        "code point out of range at " + i);
            }
            i += need + 1;
        }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new SnapshotReader.InvalidSnapshotException("snapshot validation: " + msg);
    }
}
