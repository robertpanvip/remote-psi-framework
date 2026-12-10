package org.intellij.sdk.language;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.nativeast.BuildEvent;
import dev.remotepsi.nativeast.BuildProtocol;
import dev.remotepsi.nativeast.CompactBuildProtocol;
import dev.remotepsi.nativeast.EventDrivenPsiParser;
import dev.remotepsi.nativeast.EventKind;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.nativeast.ProtocolToken;
import dev.remotepsi.nativeast.SnapshotTreeBuilder;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

/**
 * 低分配紧凑协议 vs 旧对象化协议的等价性对拍（阶段 1 正确性闸门）。
 *
 * 紧凑路径是生产路径，必须与历史对象路径逐项等价，否则建出的 PSI / nodeId 全部错位。
 */
public class CompactProtocolTest extends BasePlatformTestCase {

    private static SnapshotReader open(String prop) throws Exception {
        String p = System.getProperty(prop);
        assertNotNull("缺少系统属性 " + prop, p);
        return SnapshotReader.open(Paths.get(p));
    }

    /** token/event 序列逐项一致（类型名、偏移、种类）。 */
    public void testCompactMatchesObjectProtocolSequence() throws Exception {
        try (SnapshotReader r = open("rpsi.test.snapshot")) {
            BuildProtocol legacy = SnapshotTreeBuilder.toProtocol(r);
            CompactBuildProtocol compact = SnapshotTreeBuilder.toCompact(r);

            assertEquals("token 数", legacy.tokens.size(), compact.tokenCount);
            assertEquals("event 数", legacy.events.size(), compact.eventCount);

            for (int i = 0; i < legacy.tokens.size(); i++) {
                ProtocolToken t = legacy.tokens.get(i);
                assertEquals("token[" + i + "].start", t.start, compact.tokenStarts[i]);
                assertEquals("token[" + i + "].end", t.end, compact.tokenEnds[i]);
                assertEquals("token[" + i + "].type",
                        EventDrivenPsiParser.norm(t.type),
                        EventDrivenPsiParser.norm(compact.tokenType(i)));
            }

            for (int i = 0; i < legacy.events.size(); i++) {
                BuildEvent e = legacy.events.get(i);
                assertEquals("event[" + i + "].kind", e.kind, compact.eventKind(i));
                if (e.kind != EventKind.ADV) {
                    assertEquals("event[" + i + "].type",
                            EventDrivenPsiParser.norm(e.typeName),
                            EventDrivenPsiParser.norm(compact.eventType(i)));
                }
            }
        }
    }

    /** 两条路径建出的原生树完全一致（节点数、失配数、根 id、文本）。 */
    public void testBothPathsProduceSameTree() throws Exception {
        NativeAstBuilder b = NativeAstBuilder.getInstance();
        NativeBuildResult legacy, compact;
        try (SnapshotReader r = open("rpsi.test.snapshot")) {
            legacy = b.buildFromSnapshotLegacy(getProject(), 91001L, r, new ByidTreeService());
        }
        try (SnapshotReader r = open("rpsi.test.snapshot")) {
            compact = b.buildFromSnapshot(getProject(), 91002L, r, new ByidTreeService());
        }
        assertEquals("nodeCount", legacy.getNodeCount(), compact.getNodeCount());
        assertEquals("mismatchCount", legacy.getMismatchCount(), compact.getMismatchCount());
        assertEquals("rootId（Snapshot nodeId 与 documentId 无关）", legacy.getRootId(), compact.getRootId());
        assertEquals("PSI 文本", legacy.getPsiFile().getText(), compact.getPsiFile().getText());
    }
}
