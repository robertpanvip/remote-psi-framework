package dev.remotepsi.reader;

import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * 评审 P1-1 回归：按 documentId 在快照目录中筛选「本文档最新」快照。
 *
 * <p>旧实现在目录内取全局最新 snapshot-N.bin 再校验归属，导致当最新文件属于
 * 别的文档时，即使本文档存在更旧的合法快照也会被放弃——多文件项目偶发无法加载 PSI。
 * 本测试程序化构造交错文档/序号的快照头（不依赖 Go 工具、不依赖 IDEA 平台），
 * 直接验证 {@link SnapshotReader#latestFor(Path, long)} 的筛选语义。
 */
public class SnapshotLatestForTest {

    private final Path tmpDir;
    {
        try {
            tmpDir = Files.createTempDirectory("rpsi-latest-for");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** 构造仅含合法 header 的最小快照字节（magic + documentId 可设），足够 peek 探针读取。 */
    private byte[] header(long documentId) {
        ByteBuffer buf = ByteBuffer.allocate(136).order(ByteOrder.LITTLE_ENDIAN);
        buf.putLong(0, 0x4953505200000001L);            // MAGIC
        buf.putInt(8, SnapshotReader.PROTOCOL_VERSION);
        buf.putInt(12, SnapshotReader.HEADER_SIZE);
        buf.putLong(16, 1L);                            // session
        buf.putLong(24, documentId);                    // documentId ← 筛选依据
        buf.putLong(32, 1L);                            // tree
        buf.putLong(40, 1L);                            // snapshot
        buf.putLong(48, 1L);                            // documentVersion
        return buf.array();
    }

    private Path write(String name, long documentId) throws IOException {
        Path p = tmpDir.resolve(name);
        Files.write(p, header(documentId));
        return p;
    }

    @Test
    public void testPicksLatestWithinSameDocument() throws IOException {
        // 评审原文场景：100(doc1)、101(doc2)、102(doc1)。
        // 打开 doc1 必须得到 102；旧实现会选 101 后因归属不符放弃。
        Path s100 = write("snapshot-100.bin", 1);
        write("snapshot-101.bin", 2);
        Path s102 = write("snapshot-102.bin", 1);

        Path got = SnapshotReader.latestFor(tmpDir, 1);
        assertNotNull("应找到 doc1 的快照", got);
        assertEquals("应取同文档中序号最大的 102", s102, got);
        assertNotEquals("不能被更新但属于别的文档的 101 挡住", s100, got);
    }

    @Test
    public void testFindsOlderWhenNewestBelongsToOtherDocument() throws IOException {
        // 评审举的反例：仅 100(doc1)、101(doc2)，打开 doc1 应仍拿到 100，
        // 而不是因为全局最新的 101 属于 doc2 就放弃绑定。
        Path s100 = write("snapshot-100.bin", 1);
        write("snapshot-101.bin", 2);

        assertEquals(s100, SnapshotReader.latestFor(tmpDir, 1));
    }

    @Test
    public void testReturnsNullWhenNoMatchOrNothingLatest() throws IOException {
        write("snapshot-200.bin", 7);
        write("snapshot-201.bin", 8);
        assertNull("无属于 doc1 的快照", SnapshotReader.latestFor(tmpDir, 1));
        assertNull("目录为空时返回 null", SnapshotReader.latestFor(
                Files.createTempDirectory("rpsi-empty"), 1));
    }

    @Test
    public void testPeekDocumentIdRejectsBadMagicAndShortFile() throws IOException {
        Path s = write("snapshot-300.bin", 42);
        assertEquals(Long.valueOf(42), SnapshotReader.peekDocumentId(s));

        Path bad = tmpDir.resolve("snapshot-301.bin");
        byte[] d = header(9);
        ByteBuffer.wrap(d).putLong(0, 0xDEADBEEFL);     // 破坏 magic
        Files.write(bad, d);
        assertNull("magic 不符应跳过", SnapshotReader.peekDocumentId(bad));

        Path shortF = tmpDir.resolve("snapshot-302.bin");
        Files.write(shortF, new byte[8]);
        assertNull("文件过小应跳过", SnapshotReader.peekDocumentId(shortF));

        // 合法文件仍应被 latestFor 命中；坏 magic/短文件不干扰既有匹配。
        assertEquals(s, SnapshotReader.latestFor(tmpDir, 42));
    }
}
