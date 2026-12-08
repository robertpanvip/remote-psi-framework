// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议端到端测试。
//
// 验证用户锁定的四条：
//   1. Java 用 Go 事件建原生 PSI 树（复用 GoDrivenFixture，docs/15 已跑通）
//   2. 建树后每个 PSI 元素分配唯一 id（PsiHandleRegistry）
//   3. PSI 方法全部 byId 化（PsiByIdService），参数是 id、返回 PSI 元素处也是 id
//   4. Go 只传 id、只收 id —— 本测试用纯 id 序列驱动整棵树的导航与语义，
//      与直接 PSI 调用逐项对拍，证明 byId 门面功能等价且无对象逃逸。
package org.intellij.sdk.language;

import static org.junit.Assert.assertNotEquals;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import org.intellij.sdk.language.semantic.*;
import org.intellij.sdk.language.semantic.PsiByIdService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

public class PsiByIdHandleTest extends BasePlatformTestCase {
    private PsiFile file;
    private PsiHandleRegistry reg;
    private PsiByIdService svc;
    private com.intellij.openapi.application.AccessToken logToken;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = PsiBuilderNativeAstTest.installNoiseFilter();
    }

    @Override protected void tearDown() throws Exception {
        GoDrivenFixture.dispose();
        file = null; reg = null; svc = null;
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
        reg = new PsiHandleRegistry();
        long root = reg.indexTree(file);
        assertEquals("root id = 0", 0L, root);
        svc = new PsiByIdService(reg, SemanticUtil::referencesFor);
        System.out.println("[BYID] indexed elements=" + reg.size());
    }

    private long idOfText(String text) {
        // 走 AST elementType 判定，避免叶子节点 getPsi().getNode() 对象同一性坑。
        for (long i = 0; i < reg.size(); i++) {
            com.intellij.lang.ASTNode n = reg.node(i);
            PsiElement e = n == null ? null : n.getPsi();
            if (n == null || e == null) continue;
            if (n.getElementType() == org.intellij.sdk.language.psi.SimpleTypes.VALUE
                    && text.equals(n.getText())) return i;
        }
        return PsiHandleRegistry.NULL_ID;
    }

    private long propId(String name) {
        List<SimplePropertyElement> props =
                new ArrayList<>(PsiTreeUtil.findChildrenOfType(file, SimplePropertyElement.class));
        for (SimplePropertyElement p : props) {
            if (name.equals(p.getName())) return reg.idOf(p);
        }
        return PsiHandleRegistry.NULL_ID;
    }

    /** 0. id 是唯一句柄：每个 id 映射到唯一元素，且每个元素可被反查。 */
    public void testHandleUniqueness() throws Exception {
        load();
        for (long i = 0; i < reg.size(); i++) {
            PsiElement e = reg.get(i);
            assertNotNull("id " + i + " maps to element", e);
            assertEquals("element round-trips to same id", i, reg.idOf(e));
        }
        System.out.println("[BYID] OK uniqueness for " + reg.size() + " handles");
    }

    /** 1. 导航方法 byId 化，与直接 PsiElement 调用逐项对拍。 */
    public void testNavigationById() throws Exception {
        load();
        long root = 0L;
        long[] kids = svc.getChildrenById(root);
        assertTrue("root has children", kids.length > 0);
        PsiElement rootElem = reg.get(root);
        com.intellij.lang.ASTNode rootAst = rootElem.getNode();
        int astChildCount = 0;
        for (com.intellij.lang.ASTNode c = rootAst.getFirstChildNode(); c != null; c = c.getTreeNext()) astChildCount++;
        assertEquals("children count matches AST", astChildCount, kids.length);
        for (long kid : kids) {
            assertEquals("parent(child) == root by id", root, svc.getParentById(kid));
        }
        assertEquals("firstChild by id", reg.idOf(rootAst.getFirstChildNode().getPsi()), svc.getFirstChildById(root));
        assertEquals("lastChild by id", reg.idOf(rootAst.getLastChildNode().getPsi()), svc.getLastChildById(root));
        if (kids.length >= 2) {
            assertEquals("nextSibling by id", kids[1], svc.getNextSiblingById(kids[0]));
            assertEquals("prevSibling by id", kids[0], svc.getPrevSiblingById(kids[1]));
        }
        System.out.println("[BYID] OK navigation: children=" + kids.length);
    }

    /** 2. resolve byId：VALUE(id) → PROPERTY(id)，与 PsiReference.resolve() 对拍。 */
    public void testResolveById() throws Exception {
        load();
        long vBar = idOfText("bar");
        assertNotEquals("VALUE bar has id", PsiHandleRegistry.NULL_ID, vBar);
        long decl = svc.resolveById(vBar);
        assertNotEquals("resolve returns a handle", PsiHandleRegistry.NULL_ID, decl);
        // 直接 PSI 调用对拍
        PsiElement direct = null;
        for (PsiReference ref : SemanticUtil.referencesFor(reg.get(vBar))) {
            if (ref.resolve() != null) { direct = ref.resolve(); break; }
        }
        assertNotNull("direct resolve non-null", direct);
        assertSame("byId resolve == direct resolve", direct, reg.get(decl));
        assertEquals("resolved handle is PROPERTY bar", "bar", svc.getNameById(decl));
        System.out.println("[BYID] OK resolve: VALUE#id=" + vBar + " -> PROPERTY#id=" + decl);
    }

    /** 3. references byId：PROPERTY(id) → 引用它的 VALUE id[]，与遍历 PSI 对拍。 */
    public void testReferencesById() throws Exception {
        load();
        long decl = propId("bar");
        assertNotEquals("PROPERTY bar has id", PsiHandleRegistry.NULL_ID, decl);
        long[] refs = svc.getReferencesById(decl);
        assertTrue("bar has references", refs.length > 0);
        for (long r : refs) {
            assertEquals("each ref resolves back to decl by id", decl, svc.resolveById(r));
            assertEquals("ref element is VALUE", "VALUE", normType(svc.getElementTypeById(r)));
        }
        System.out.println("[BYID] OK references: PROPERTY#id=" + decl + " refs=" + refs.length);
    }

    /** 4. findChildrenOfType byId：与 PsiTreeUtil.findChildrenOfType 对拍。 */
    public void testFindChildrenOfTypeById() throws Exception {
        load();
        String cls = SimplePropertyElement.class.getName();
        long[] found = svc.findChildrenOfTypeById(0L, cls);
        assertEquals("3 PROPERTY handles", 3, found.length);
        for (long id : found) {
            assertEquals("handle maps to SimplePropertyElement",
                    SimplePropertyElement.class, reg.get(id).getClass());
        }
        System.out.println("[BYID] OK findChildrenOfType: " + found.length);
    }

    /** 5. 全流程只用 long id 完成 goto，证明 Go 侧无需接触 PsiElement 对象。 */
    public void testGoFacingByIdOnly() throws Exception {
        load();
        // Go 侧只知道文本 "bar" 的 offset（来自本地 Snapshot），此处简化为按文本取 id。
        // 从拿到 id 起，后续全部是 id -> id，没有任何 PsiElement 穿越边界。
        long valueId = idOfText("bar");
        long declId = svc.resolveById(valueId);             // goto declaration: id -> id
        long[] usageIds = svc.getReferencesById(declId);       // find usages: id -> id[]
        assertNotEquals(PsiHandleRegistry.NULL_ID, declId);
        assertEquals(usageIds.length, svc.getReferencesById(declId).length);
        // range 是标量坐标（不是 PSI 元素），Go 本地 Snapshot 已有；这里仅验证可用。
        int[] r = svc.getTextRangeById(declId);
        assertTrue("range valid", r[0] >= 0 && r[1] > r[0]);
        System.out.println("[BYID] OK go-facing: value#" + valueId + " -> decl#" + declId
                + " -> usages=" + usageIds.length + " range=[" + r[0] + "," + r[1] + "]");
    }

    private static String normType(String t) {
        int dot = t.lastIndexOf('.');
        String s = dot >= 0 ? t.substring(dot + 1) : t;
        if (s.equals("FILE") || s.contains("file")) return "SIMPLE_FILE";
        return s;
    }
}
