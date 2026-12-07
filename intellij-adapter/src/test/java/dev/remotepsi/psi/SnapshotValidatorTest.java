package dev.remotepsi.reader;

import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 整改 P1-3 测试：SnapshotValidator 对恶意/畸形 Snapshot 的拒绝能力。
 * 全部快照在测试内程序化构造（不依赖 Go 工具），逐一覆盖攻击面：
 * 溢出、负值、越界 index、重复 nodeId、循环树、非法 TextRange、截断、非法 UTF-8。
 */
public class SnapshotValidatorTest {

    // ---- 程序化 Snapshot 构造 ----

    private static final int HDR = 136;

    /** 单条 NodeRecord 的可编辑表示。 */
    static final class N {
        long id = 1;
        int type = 2, flags = 1;
        long parent = -1, firstChild = -1, nextSibling = -1;
        int startU16, endU16, startByte, endByte;
        int nameOff = 0, nameLen = 0;
        N(long id) { this.id = id; }
    }

    static byte[] build(String source, String[] names, N... nodes) {
        byte[] src = source.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream sp = new java.io.ByteArrayOutputStream();
        for (String n : names) {
            if (n == null) continue;
            try { sp.write(n.getBytes(StandardCharsets.UTF_8)); } catch (IOException e) { throw new RuntimeException(e); }
        }
        byte[] stringPool = sp.toByteArray();
        // 注：nameOff 由测试用例手动设置（本测试不构造带名字的合法节点）

        long nodeTableOffset = HDR;
        long nodeTableBytes = (long) nodes.length * SnapshotReader.NODE_RECORD_SIZE;
        long stringTableOffset = nodeTableOffset + nodeTableBytes;
        long sourceTextOffset = stringTableOffset + stringPool.length;
        long totalSize = sourceTextOffset + src.length;

        ByteBuffer buf = ByteBuffer.allocate((int) totalSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(0, 0x4953505200000001L);
        buf.putInt(8, SnapshotReader.PROTOCOL_VERSION);
        buf.putInt(12, SnapshotReader.HEADER_SIZE);
        buf.putLong(16, 9L);            // session
        buf.putLong(24, 9000L);         // document
        buf.putLong(32, 9001L);         // tree
        buf.putLong(40, 9001L);         // snapshot
        buf.putLong(48, 1L);            // documentVersion
        buf.putLong(56, 0L);            // rootIndex
        buf.putLong(64, nodeTableOffset);
        buf.putLong(72, nodes.length);
        buf.putLong(80, stringTableOffset);
        buf.putLong(88, stringPool.length);
        buf.putLong(96, sourceTextOffset);
        buf.putLong(104, src.length);
        buf.putLong(112, totalSize);
        buf.putInt(120, 1);             // languageId toy
        buf.putInt(124, 1);             // parserVersion
        buf.putLong(128, 0L);           // reserved

        for (int i = 0; i < nodes.length; i++) {
            N n = nodes[i];
            int base = (int) (nodeTableOffset + (long) i * SnapshotReader.NODE_RECORD_SIZE);
            buf.putLong(base, n.id);
            buf.putInt(base + 8, n.type);
            buf.putInt(base + 12, n.flags);
            buf.putLong(base + 16, n.parent);
            buf.putLong(base + 24, n.firstChild);
            buf.putLong(base + 32, n.nextSibling);
            buf.putInt(base + 40, n.startU16);
            buf.putInt(base + 44, n.endU16);
            buf.putInt(base + 48, n.startByte);
            buf.putInt(base + 52, n.endByte);
            buf.putInt(base + 56, n.nameOff);
            buf.putInt(base + 60, n.nameLen);
        }
        System.arraycopy(stringPool, 0, buf.array(), (int) stringTableOffset, stringPool.length);
        System.arraycopy(src, 0, buf.array(), (int) sourceTextOffset, src.length);
        return buf.array();
    }

    /** 合法基线：root(0) + leaf(1)。 */
    static byte[] validTwoNodes() {
        N root = new N(111);
        root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        root.firstChild = 1;
        N leaf = new N(222);
        leaf.parent = 0;
        leaf.startU16 = 0; leaf.endU16 = 5; leaf.startByte = 0; leaf.endByte = 5;
        return build("hello", new String[0], root, leaf);
    }

    static SnapshotReader openBytes(byte[] data, Path dir) throws IOException {
        Path p = dir.resolve("snap-" + System.nanoTime() + ".bin");
        Files.write(p, data);
        return SnapshotReader.open(p);
    }

    private final Path tmpDir;
    {
        try {
            tmpDir = Files.createTempDirectory("rpsi-validate");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    // ---- 基线 ----

    @Test
    public void testValidSnapshotPasses() throws IOException {
        try (SnapshotReader r = openBytes(validTwoNodes(), tmpDir)) {
            assertEquals(2, r.nodeTableCount);
            assertEquals("hello", r.sourceText());
            assertNotNull(r.findElementAt(0));
        }
    }

    // ---- Header / Section ----

    @Test
    public void testBadMagicRejected() throws IOException {
        byte[] d = validTwoNodes();
        ByteBuffer.wrap(d).putLong(0, 0xDEADBEEFL);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("bad magic must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    @Test
    public void testWrongProtocolRejected() throws IOException {
        byte[] d = validTwoNodes();
        ByteBuffer.wrap(d).putInt(8, 3);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("protocol 3 must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    @Test
    public void testNodeCountOverflowRejected() throws IOException {
        byte[] d = validTwoNodes();
        // count = 2^61 -> count*64 溢出为 0，表"消失"——必须被拒绝
        ByteBuffer.wrap(d).putLong(72, 1L << 61);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("count overflow must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    @Test
    public void testNegativeInterpretedOffsetRejected() throws IOException {
        byte[] d = validTwoNodes();
        // Go uint64 溢出值在 Java long 中为负
        ByteBuffer.wrap(d).putLong(64, -1L);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("negative offset must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    @Test
    public void testSourceTextOffsetOverflowRejected() throws IOException {
        byte[] d = validTwoNodes();
        // sourceTextOffset 接近 Long.MAX：+size 溢出为负
        ByteBuffer.wrap(d).putLong(96, Long.MAX_VALUE - 4);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("source text overflow must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    @Test
    public void testTruncatedFileRejected() throws IOException {
        byte[] d = validTwoNodes();
        byte[] cut = new byte[d.length - 3];
        System.arraycopy(d, 0, cut, 0, cut.length);
        try (SnapshotReader r = openBytes(cut, tmpDir)) { fail("truncated file must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    @Test
    public void testRootIndexOutOfBoundsRejected() throws IOException {
        byte[] d = validTwoNodes();
        ByteBuffer.wrap(d).putLong(56, 99L);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("root index OOB must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException expected) { }
    }

    // ---- Node ----

    @Test
    public void testDuplicateNodeIdRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5; root.firstChild = 1;
        N leaf = new N(111); // 与 root 重复
        leaf.parent = 0;
        leaf.startU16 = 0; leaf.endU16 = 5; leaf.startByte = 0; leaf.endByte = 5;
        byte[] d = build("hello", new String[0], root, leaf);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("duplicate nodeId must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("duplicate nodeId"));
        }
    }

    @Test
    public void testZeroNodeIdRejected() throws IOException {
        N root = new N(0);
        root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        byte[] d = build("hello", new String[0], root);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("nodeId 0 must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("nodeId 0"));
        }
    }

    @Test
    public void testParentIndexOutOfBoundsRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5; root.firstChild = 1;
        N leaf = new N(222); leaf.parent = 42; // 越界
        leaf.startU16 = 0; leaf.endU16 = 5; leaf.startByte = 0; leaf.endByte = 5;
        byte[] d = build("hello", new String[0], root, leaf);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("parent index OOB must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("parent index"));
        }
    }

    @Test
    public void testSelfParentRejected() throws IOException {
        N root = new N(111); root.parent = 0; // 自引用
        root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        byte[] d = build("hello", new String[0], root);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("self parent must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("self parent"));
        }
    }

    @Test
    public void testInvalidByteRangeRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 999; // 越过 source
        byte[] d = build("hello", new String[0], root);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("byte range OOB must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("byte range"));
        }
    }

    @Test
    public void testInvalidUtf16RangeRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 9; root.endU16 = 2; // start > end
        root.startByte = 0; root.endByte = 5;
        byte[] d = build("hello", new String[0], root);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("inverted utf16 range must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("utf16 range"));
        }
    }

    @Test
    public void testNameRangeOutOfBoundsRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        root.nameOff = 0; root.nameLen = 500; // 越过 string table
        byte[] d = build("hello", new String[0], root);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("name range OOB must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("name range"));
        }
    }

    // ---- Tree（循环/孤儿/深度） ----

    @Test
    public void testSiblingCycleRejected() throws IOException {
        // 两个子节点互指 nextSibling 成环
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        root.firstChild = 1;
        N a = new N(222); a.parent = 0; a.nextSibling = 2;
        a.startU16 = 0; a.endU16 = 2; a.startByte = 0; a.endByte = 2;
        N b = new N(333); b.parent = 0; b.nextSibling = 1; // 回指 a
        b.startU16 = 2; b.endU16 = 5; b.startByte = 2; b.endByte = 5;
        byte[] d = build("hello", new String[0], root, a, b);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("sibling cycle must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("cycle"));
        }
    }

    @Test
    public void testParentCycleRejected() throws IOException {
        // parent 链成环（A->B->A），且不在 root 可达路径内直接成环的场景：
        // root.child = A；A.parent = root? 无法在记录里表达 parent=root 且成环。
        // 构造：root.firstChild=A, A.parent=0? 那是合法树。
        // 真正的 parent 环：A.firstChild=B, B.firstChild=A（child 链成环）
        N a = new N(111); a.type = 1; a.flags = 0;
        a.startU16 = 0; a.endU16 = 5; a.startByte = 0; a.endByte = 5;
        a.firstChild = 1;
        N b = new N(222); b.parent = 0; b.firstChild = 0; // 回指 A
        b.startU16 = 0; b.endU16 = 2; b.startByte = 0; b.endByte = 2;
        byte[] d = build("hello", new String[0], a, b);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("child cycle must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("cycle"));
        }
    }

    @Test
    public void testOrphanNodeRejected() throws IOException {
        // 孤儿节点：不挂到 root 树上
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 3; root.startByte = 0; root.endByte = 3;
        N orphan = new N(222); // parent 无效 -> 既不校验通过也不可达
        orphan.startU16 = 3; orphan.endU16 = 5; orphan.startByte = 3; orphan.endByte = 5;
        byte[] d = build("hello", new String[0], root, orphan);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("orphan node must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("unreachable") || e.getMessage().contains("parent index"));
        }
    }

    @Test
    public void testExcessiveDepthRejected() throws IOException {
        int depth = SnapshotValidator.MAX_TREE_DEPTH + 2;
        N[] nodes = new N[depth];
        for (int i = 0; i < depth; i++) {
            nodes[i] = new N(1000 + i);
            nodes[i].type = 1; nodes[i].flags = 0;
            nodes[i].startU16 = 0; nodes[i].endU16 = 5;
            nodes[i].startByte = 0; nodes[i].endByte = 5;
            if (i > 0) nodes[i - 1].firstChild = i;
            if (i > 0) nodes[i].parent = i - 1;
        }
        byte[] d = build("hello", new String[0], nodes);
        try (SnapshotReader r = openBytes(d, tmpDir)) { fail("excessive depth must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("depth"));
        }
    }

    // ---- Text ----

    @Test
    public void testInvalidUtf8Rejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 6; root.startByte = 0; root.endByte = 6;
        byte[] raw = build("abcdef", new String[0], root);
        int srcStart = raw.length - 6;
        raw[srcStart] = (byte) 0xFF; // 非法起始字节
        try (SnapshotReader r = openBytes(raw, tmpDir)) { fail("invalid UTF-8 must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("UTF-8"));
        }
    }

    @Test
    public void testOverlongUtf8Rejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        byte[] raw = build("abcde", new String[0], root);
        int srcStart = raw.length - 5;
        // 0xC0 0x80 = overlong NUL
        raw[srcStart] = (byte) 0xC0;
        raw[srcStart + 1] = (byte) 0x80;
        try (SnapshotReader r = openBytes(raw, tmpDir)) { fail("overlong UTF-8 must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("UTF-8"));
        }
    }

    @Test
    public void testEncodedSurrogateRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 5; root.startByte = 0; root.endByte = 5;
        byte[] raw = build("abcde", new String[0], root);
        int srcStart = raw.length - 5;
        // 0xED 0xA0 0x80 = U+D800 的 CESU-8 编码
        raw[srcStart] = (byte) 0xED;
        raw[srcStart + 1] = (byte) 0xA0;
        raw[srcStart + 2] = (byte) 0x80;
        try (SnapshotReader r = openBytes(raw, tmpDir)) { fail("encoded surrogate must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("surrogate"));
        }
    }

    @Test
    public void testTruncatedUtf8SequenceRejected() throws IOException {
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 4; root.startByte = 0; root.endByte = 4;
        byte[] raw = build("abcd", new String[0], root);
        int srcStart = raw.length - 4;
        // 0xE4 后缺少 2 个续字节（直接截断文件尾也可，这里替换最后一个字节后截断）
        raw[srcStart + 3] = (byte) 0xE4;
        byte[] cut = new byte[raw.length]; // 保持 totalSize 不变，但序列残缺（0xE4 在末尾无续字节）
        System.arraycopy(raw, 0, cut, 0, raw.length);
        try (SnapshotReader r = openBytes(cut, tmpDir)) { fail("truncated UTF-8 must be rejected"); }
        catch (SnapshotReader.InvalidSnapshotException e) {
            assertTrue(e.getMessage().contains("UTF-8"));
        }
    }

    @Test
    public void testValidNonBmpUtf8Accepted() throws IOException {
        // emoji（4 字节 UTF-8，surrogate pair）必须被接受
        N root = new N(111); root.type = 1; root.flags = 0;
        root.startU16 = 0; root.endU16 = 3; root.startByte = 0; root.endByte = 4;
        byte[] d = build("😀", new String[0], root);
        try (SnapshotReader r = openBytes(d, tmpDir)) {
            assertEquals("😀", r.sourceText());
        }
    }
}
