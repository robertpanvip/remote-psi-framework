package org.intellij.sdk.language;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.nativeast.BuildProtocol;
import dev.remotepsi.nativeast.CompactBuildProtocol;
import dev.remotepsi.nativeast.EventKind;
import dev.remotepsi.nativeast.SnapshotTreeBuilder;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

/**
 * 阶段 1 边界验证：空文件 + 超深嵌套。
 *
 * 深链（默认 4000 层复合节点，受 SnapshotValidator 4096 层硬上限约束）验证 toCompact
 * 的显式栈迭代遍历在合法最深快照上正确：event 结构 = depth START + 1 ADV + depth END。
 * toCompact 本身用显式栈，不依赖 JVM 调用栈（协议放宽深度上限后仍可工作）。
 */
public class CompactEdgeTest extends BasePlatformTestCase {

    private static SnapshotReader open(String prop) throws Exception {
        String p = System.getProperty(prop);
        assertNotNull("缺少系统属性 " + prop, p);
        return SnapshotReader.open(Paths.get(p));
    }

    /** 空文件快照：紧凑路径与对象路径都产出一致的空协议。 */
    public void testEmptySource() throws Exception {
        try (SnapshotReader r = open("rpsi.edge.empty")) {
            BuildProtocol legacy = SnapshotTreeBuilder.toProtocol(r);
            CompactBuildProtocol compact = SnapshotTreeBuilder.toCompact(r);
            assertEquals("token 数", legacy.tokens.size(), compact.tokenCount);
            assertEquals("event 数", legacy.events.size(), compact.eventCount);
        }
    }

    /** 20000 层深链：迭代遍历不栈溢出，且 START/ADV/END 结构与深度吻合。 */
    public void testDeepChainNoStackOverflow() throws Exception {
        try (SnapshotReader r = open("rpsi.edge.deep")) {
            CompactBuildProtocol c = SnapshotTreeBuilder.toCompact(r);
            int depth = Integer.parseInt(System.getProperty("rpsi.edge.depth", "20000"));
            assertEquals("深链节点数", depth + 1, r.nodeTableCount);
            assertEquals("ADV 恰好 1 个（末端叶子）", 1, countKind(c, EventKind.ADV));
            assertEquals("START = 深度", depth, countKind(c, EventKind.START));
            assertEquals("END = 深度", depth, countKind(c, EventKind.END));
        }
    }

    /**
     * 深链的 START/END 严格配对（栈平衡）：任意前缀 START 数 >= END 数，末尾归零。
     *
     * 注：这里不对拍旧 toProtocol——旧实现用递归 emitNode，在 4000 层深链上直接
     * StackOverflowError（实测），那正是迭代改造要消除的问题。新路径用显式栈，
     * 对此场景必须完整产出 Balanced 的 event 序列。
     */
    public void testDeepChainEventsBalanced() throws Exception {
        try (SnapshotReader r = open("rpsi.edge.deep")) {
            CompactBuildProtocol c = SnapshotTreeBuilder.toCompact(r);
            int depth = Integer.parseInt(System.getProperty("rpsi.edge.depth", "4000"));
            int open = 0;
            for (int i = 0; i < c.eventCount; i++) {
                EventKind k = c.eventKind(i);
                if (k == EventKind.START) open++;
                else if (k == EventKind.END) {
                    open--;
                    assertTrue("event[" + i + "] END 多于 START", open >= 0);
                }
            }
            assertEquals("所有 START 必须闭合", 0, open);
            assertEquals("深链总 event 数", depth * 2 + 1, c.eventCount);
        }
    }

    private static int countKind(CompactBuildProtocol c, EventKind kind) {
        int n = 0;
        for (int i = 0; i < c.eventCount; i++) if (c.eventKind(i) == kind) n++;
        return n;
    }
}
