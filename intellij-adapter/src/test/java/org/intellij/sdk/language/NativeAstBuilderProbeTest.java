// 阶段 1 验收探针（docs/18）：生产版通用建树链路 in IDEA 测试环境。
//
// 验证：Go emitbuild 协议 → NativeAstBuilder（通用 elementType，零语言语义）
//   → 原生 PSI 树（getNode() 非 null、PsiTreeUtil 可遍历）
//   → byId dispatch 返回真实父子/导航 id
// 与 test 版 GoDrivenFixture 的区别：本测试完全走 main 的生产组件，不依赖 SimpleLanguage/
// SimpleTypes 等测试专用类，证明生产链路可独立成立。
package org.intellij.sdk.language;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.psi.ByIdCommandServer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class NativeAstBuilderProbeTest extends BasePlatformTestCase {

    private static final long DOC = 9001L;

    private PsiFile readProtocolAndBuild(ByidTreeService svc) throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull("need -Drpsi.native.build.protocol", protoPath);
        String text = new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8);
        NativeAstBuilder builder = new NativeAstBuilder();
        NativeBuildResult r = builder.buildFromProtocol(getProject(), DOC, text, svc);
        assertEquals("root id 0", 0L, r.getRootId());
        assertEquals("protocol token stream aligns with lexer", 0, r.getMismatchCount());
        assertTrue("built non-trivial tree", r.getNodeCount() >= 3);
        return r.getPsiFile();
    }

    private long[] dispatch(ByidTreeService svc, int op, long... args) {
        byte[] resp = svc.dispatch(DOC, ByIdCommandServer.encodeRequest(op, args));
        assertEquals("status 0", 0, ByIdCommandServer.responseStatus(resp));
        return ByIdCommandServer.decodeStatus(resp);
    }

    public void testNativeTreeAndByIdDispatch() throws Exception {
        ByidTreeService svc = new ByidTreeService();
        PsiFile file = readProtocolAndBuild(svc);

        // ---- 原生 PSI 树断言 ----
        assertNotNull("psi file built", file);
        assertNotNull("native AST node present", file.getNode());
        assertEquals("bound in byId service", 1, svc.boundDocumentCount());
        assertSame("service holds same file", file, svc.file(DOC));

        int composites = 0;
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(file, PsiElement.class)) {
            if (e.getNode() != null && !e.getNode().getElementType().toString().contains("WHITE_SPACE")) {
                composites++;
            }
        }
        System.out.println("[NATIVE-AST] file=" + file.getName()
                + " nodeCount=" + svc.executor(DOC).registry().size()
                + " traversableChildren=" + composites);

        // ---- byId 导航：根节点 children ----
        long[] children = dispatch(svc, ByIdCommandServer.Op.GET_CHILDREN_BY_ID, 0L);
        assertTrue("root has children", children.length > 0);
        long firstChild = children[0];

        // getParentById(firstChild) 必须回到根 0（O(1) 邻接缓存路径）
        long[] parent = dispatch(svc, ByIdCommandServer.Op.GET_PARENT_BY_ID, firstChild);
        assertEquals("parent of first child is root", 1, parent.length);
        assertEquals("parent id == 0", 0L, parent[0]);

        // getNextSiblingById：若有两个以上子节点，第二个的 prev 应是第一个
        if (children.length >= 2) {
            long[] prev = dispatch(svc, ByIdCommandServer.Op.GET_PREV_SIBLING_BY_ID, children[1]);
            assertEquals("prev sibling", 1, prev.length);
            assertEquals("prev of second == first", firstChild, prev[0]);
        }

        // getContainingFileById 任意节点都回到 0
        long[] containing = dispatch(svc, ByIdCommandServer.Op.GET_CONTAINING_FILE_BY_ID, firstChild);
        assertEquals("containing file id 0", 1, containing.length);
        assertEquals("containing file == 0", 0L, containing[0]);

        System.out.println("[NATIVE-AST] OK children=" + children.length
                + " parent/prev/containingFile byId verified");
    }
}
