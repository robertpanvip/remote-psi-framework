// PSI API 覆盖矩阵补齐验收（docs/20 §9 批次 1–5）：Simple 原生树上的对拍测试。
//
// 覆盖：批次 1 标量导航、批次 2 元素关系、批次 3 PsiReference 属性、
// 批次 4–5 中不依赖数字 typeId 的树工具（deepest/isAncestor/depth/commonContext/leaf/collect）。
// 所有方法经 ByIdCommandServer.dispatch 发纯整数命令帧，与真实 PSI 直调逐项对拍。
// typeId 过滤类方法（findChildOfType 等）因 Simple elementType 无数字 id，
// 放到生产树测试 PsiApiTypeFilterTest。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.ByIdCommandServer;
import org.intellij.sdk.language.semantic.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class PsiApiAlignmentTest extends BasePlatformTestCase {
    private PsiFile file;
    private RealPsiByIdExecutor executor;
    private ByIdCommandServer server;
    private com.intellij.openapi.application.AccessToken logToken;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = PsiBuilderNativeAstTest.installNoiseFilter();
    }
    @Override protected void tearDown() throws Exception {
        GoDrivenFixture.dispose();
        file = null; executor = null; server = null;
        if (logToken != null) logToken.finish();
        super.tearDown();
    }
    private void load() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull("need -Drpsi.native.build.protocol", protoPath);
        NativeBuildProtocol protocol = NativeBuildProtocol.parse(
                new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8));
        file = GoDrivenFixture.createFile(getProject(), protocol);
        assertNotNull(file);
        executor = new RealPsiByIdExecutor(file, SemanticUtil::referencesFor);
        server = ByIdCommandServer.forDispatch(executor);
    }

    /** 经命令帧调用，断言 status 0。 */
    private byte[] cmd(int op, long... args) {
        byte[] resp = server.dispatch(ByIdCommandServer.encodeRequest(op, args));
        assertEquals("status 0 for op " + op, 0, ByIdCommandServer.responseStatus(resp));
        return resp;
    }
    private long one(int op, long... args) {
        long[] ids = ByIdCommandServer.decodeStatus(cmd(op, args));
        assertEquals("one id for op " + op, 1, ids.length);
        return ids[0];
    }
    private long[] many(int op, long... args) {
        return ByIdCommandServer.decodeStatus(cmd(op, args));
    }
    private long idOfText(String text) {
        for (long i = 0; i < executor.registry().size(); i++) {
            ASTNode n = executor.registry().node(i);
            PsiElement e = n == null ? null : n.getPsi();
            if (n == null || e == null) continue;
            if (n.getElementType() == org.intellij.sdk.language.psi.SimpleTypes.VALUE
                    && text.equals(n.getText())) return i;
        }
        return PsiHandleRegistry.NULL_ID;
    }
    private PsiElement elem(long id) { return executor.registry().get(id); }

    // ── 批次 1：标量导航 ──────────────────────────────────────────────────
    public void testBatch1ScalarNavigation() throws Exception {
        load();
        long root = 0L;
        PsiElement re = elem(root);
        assertEquals("getTextLength", re.getTextLength(),
                (int) one(ByIdCommandServer.Op.GET_TEXT_LENGTH_BY_ID, root));
        assertEquals("getTextOffset", re.getTextOffset(),
                (int) one(ByIdCommandServer.Op.GET_TEXT_OFFSET_BY_ID, root));

        // 第一个 PROPERTY 元素：对拍 textRangeInParent / startOffsetInParent
        long prop = one(ByIdCommandServer.Op.GET_FIRST_CHILD_BY_ID, root);
        PsiElement pe = elem(prop);
        assertEquals("getStartOffsetInParent", pe.getStartOffsetInParent(),
                (int) one(ByIdCommandServer.Op.GET_START_OFFSET_IN_PARENT_BY_ID, prop));
        long[] tr = many(ByIdCommandServer.Op.GET_TEXT_RANGE_IN_PARENT_BY_ID, prop);
        assertEquals("textRangeInParent start", pe.getTextRangeInParent().getStartOffset(), (int) tr[0]);
        assertEquals("textRangeInParent end", pe.getTextRangeInParent().getEndOffset(), (int) tr[1]);

        // findElementAt：在 root 相对 offset 0 找元素，应命中真实 PSI
        long at = one(ByIdCommandServer.Op.FIND_ELEMENT_AT_BY_ID, root, 0L);
        assertFalse("findElementAt returns handle", at == PsiHandleRegistry.NULL_ID);
        PsiElement expected = re.findElementAt(0);
        assertEquals("findElementAt == real PSI", executor.registry().idOf(expected), at);
        System.out.println("[ALIGN] OK batch1 scalar navigation");
    }

    // ── 批次 2：元素关系 ──────────────────────────────────────────────────
    public void testBatch2ElementRelations() throws Exception {
        load();
        long root = 0L;
        assertEquals("isValid true", 1L, one(ByIdCommandServer.Op.IS_VALID_BY_ID, root));
        assertEquals("isEquivalentTo self", 1L,
                one(ByIdCommandServer.Op.IS_EQUIVALENT_TO_BY_ID, root, root));
        assertEquals("getNavigationElement == self", root,
                one(ByIdCommandServer.Op.GET_NAVIGATION_ELEMENT_BY_ID, root));
        assertEquals("getOriginalElement == self", root,
                one(ByIdCommandServer.Op.GET_ORIGINAL_ELEMENT_BY_ID, root));
        // textContains：root 文本含 'f'（foo），不含 'Ω'
        assertEquals("textContains 'f'", 1L,
                one(ByIdCommandServer.Op.TEXT_CONTAINS_BY_ID, root, (long) 'f'));
        assertEquals("textContains 'Ω' false", 0L,
                one(ByIdCommandServer.Op.TEXT_CONTAINS_BY_ID, root, (long) 'Ω'));
        // isPhysical/isWritable：对拍真实值（LightVirtualFile 下 isPhysical=false）
        assertEquals("isPhysical", elem(root).isPhysical() ? 1L : 0L,
                one(ByIdCommandServer.Op.IS_PHYSICAL_BY_ID, root));
        assertEquals("isWritable", elem(root).isWritable() ? 1L : 0L,
                one(ByIdCommandServer.Op.IS_WRITABLE_BY_ID, root));
        System.out.println("[ALIGN] OK batch2 element relations");
    }

    // ── 批次 3：PsiReference 属性 ─────────────────────────────────────────
    public void testBatch3ReferenceAttributes() throws Exception {
        load();
        long vBar = idOfText("bar");
        assertFalse("VALUE bar exists", vBar == PsiHandleRegistry.NULL_ID);
        // getReferenceElementById：引用所属元素 == owner 自身
        assertEquals("getReferenceElement == owner", vBar,
                one(ByIdCommandServer.Op.GET_REFERENCE_ELEMENT_BY_ID, vBar));
        // rangeInElement / absoluteRange：与真实 PsiReference 对拍
        PsiElement e = elem(vBar);
        com.intellij.psi.PsiReference ref = SemanticUtil.referencesFor(e)[0];
        long[] rin = many(ByIdCommandServer.Op.GET_RANGE_IN_ELEMENT_BY_ID, vBar);
        assertEquals("rangeInElement start", ref.getRangeInElement().getStartOffset(), (int) rin[0]);
        assertEquals("rangeInElement end", ref.getRangeInElement().getEndOffset(), (int) rin[1]);
        long[] abs = many(ByIdCommandServer.Op.GET_ABSOLUTE_RANGE_BY_ID, vBar);
        assertEquals("absoluteRange start", ref.getAbsoluteRange().getStartOffset(), (int) abs[0]);
        assertEquals("absoluteRange end", ref.getAbsoluteRange().getEndOffset(), (int) abs[1]);
        assertEquals("isSoft", ref.isSoft() ? 1L : 0L, one(ByIdCommandServer.Op.IS_SOFT_BY_ID, vBar));
        // findReferenceAt：在 bar 的 VALUE 相对 offset 0 处应找到引用
        long refAt = one(ByIdCommandServer.Op.FIND_REFERENCE_AT_BY_ID, vBar, 0L);
        assertEquals("findReferenceAt == ref element", executor.registry().idOf(ref.getElement()), refAt);
        System.out.println("[ALIGN] OK batch3 reference attributes");
    }

    // ── 批次 4–5：树工具（非 typeId 依赖）─────────────────────────────────
    public void testTreeUtilNavigation() throws Exception {
        load();
        long root = 0L;
        PsiElement re = elem(root);
        assertEquals("getDeepestFirst", executor.registry().idOf(PsiTreeUtil.getDeepestFirst(re)),
                one(ByIdCommandServer.Op.GET_DEEPEST_FIRST_BY_ID, root));
        assertEquals("getDeepestLast", executor.registry().idOf(PsiTreeUtil.getDeepestLast(re)),
                one(ByIdCommandServer.Op.GET_DEEPEST_LAST_BY_ID, root));

        long prop = one(ByIdCommandServer.Op.GET_FIRST_CHILD_BY_ID, root);
        assertEquals("isAncestor(root, prop, true)", 1L,
                one(ByIdCommandServer.Op.IS_ANCESTOR_BY_ID, root, prop, 1L));
        assertEquals("isAncestor(prop, prop, true) false", 0L,
                one(ByIdCommandServer.Op.IS_ANCESTOR_BY_ID, prop, prop, 1L));
        assertEquals("getDepth(root, prop)", PsiTreeUtil.getDepth(elem(prop), re),
                (int) one(ByIdCommandServer.Op.GET_DEPTH_BY_ID, root, prop));

        // commonContext：两个 sibling property 的公共上下文是 root
        long lastProp = one(ByIdCommandServer.Op.GET_LAST_CHILD_BY_ID, root);
        assertEquals("findCommonContext", executor.registry().idOf(
                        PsiTreeUtil.findCommonContext(elem(prop), elem(lastProp))),
                one(ByIdCommandServer.Op.FIND_COMMON_CONTEXT_BY_ID, prop, lastProp));

        // collectElements：后代总数与真实遍历一致
        long[] collected = many(ByIdCommandServer.Op.COLLECT_ELEMENTS_BY_ID, root);
        int realDescendants = 0;
        for (PsiElement ignored : PsiTreeUtil.findChildrenOfType(re, PsiElement.class)) realDescendants++;
        assertEquals("collectElements count", realDescendants, collected.length);

        // leaf 导航：deepestFirst 之后应有 nextLeaf
        long leaf = one(ByIdCommandServer.Op.GET_DEEPEST_FIRST_BY_ID, root);
        long next = one(ByIdCommandServer.Op.NEXT_LEAF_BY_ID, leaf);
        assertEquals("nextLeaf == real", executor.registry().idOf(PsiTreeUtil.nextLeaf(elem(leaf))), next);
        long prev = one(ByIdCommandServer.Op.PREV_LEAF_BY_ID, next);
        assertEquals("prevLeaf round-trip", leaf, prev);
        System.out.println("[ALIGN] OK tree-util navigation");
    }
}
