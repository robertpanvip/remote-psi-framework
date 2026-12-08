// 研究分支 research/pk-builder-native-ast：真实 executor 端到端测试。
//
// 证明「跨进程探针里的假表」已换成「真实原生 PSI 树」：
//   1. Java 用 Go 事件经 PsiBuilder 建出真实 PSI 树（GoDrivenFixture）；
//   2. PsiHandleRegistry 对真实树做 AST 前序遍历，前序序号绑定为稳定 id；
//   3. RealPsiByIdExecutor 持真实树、所有方法在 IDEA 读锁内执行；
//   4. 通过 ByIdCommandServer.dispatch 发纯整数命令帧（与 Go 跨进程完全同一分派逻辑），
//      Go 只传 id、只收 id，结果与直接 PSI 调用逐项对拍。
package org.intellij.sdk.language;

import static org.junit.Assert.assertNotEquals;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.ByIdCommandServer;
import org.intellij.sdk.language.semantic.*;
import org.intellij.sdk.language.semantic.PsiByIdService;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class RealPsiByIdExecutorTest extends BasePlatformTestCase {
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
        // 真实 PSI 树 + Simple 引用来源注入（生产走 IDEA contributor，此处确定性构造）
        executor = new RealPsiByIdExecutor(file, SemanticUtil::referencesFor);
        server = ByIdCommandServer.forDispatch(executor);
    }

    /** 通过命令帧调用：Go 只发 [op][id]，只收 id[]。 */
    private byte[] cmd(int op, long... args) {
        byte[] resp = server.dispatch(ByIdCommandServer.encodeRequest(op, args));
        assertEquals("response status 0", 0, ByIdCommandServer.responseStatus(resp));
        return resp;
    }

    private long one(int op, long... args) {
        long[] ids = ByIdCommandServer.decodeStatus(cmd(op, args));
        assertEquals("one id", 1, ids.length);
        return ids[0];
    }

    private long idOfText(String text) {
        for (long i = 0; i < executor.registry().size(); i++) {
            com.intellij.lang.ASTNode n = executor.registry().node(i);
            PsiElement e = n == null ? null : n.getPsi();
            if (n == null || e == null) continue;
            if (n.getElementType() == org.intellij.sdk.language.psi.SimpleTypes.VALUE
                    && text.equals(n.getText())) return i;
        }
        return PsiHandleRegistry.NULL_ID;
    }

    /** 0. id 绑定：每个 id 映射到真实树上的唯一元素，根 id=0。 */
    public void testIdBindingToRealTree() throws Exception {
        load();
        assertEquals("root id = 0", 0L, executor.boundRootId());
        int n = executor.registry().size();
        assertTrue("real tree has handles", n > 0);
        for (long i = 0; i < n; i++) {
            PsiElement e = executor.registry().get(i);
            assertNotNull("id " + i + " maps to real element", e);
            assertEquals("element round-trips to same id", i, executor.registry().idOf(e));
        }
        System.out.println("[REAL-EXEC] OK id-binding: " + n + " handles on real PSI tree");
    }

    /** 1. 导航命令：getXxxById 经命令帧命中真实树，结果与直接 PSI 对拍。 */
    public void testNavigationCommands() throws Exception {
        load();
        long root = 0L;
        long[] kids = ByIdCommandServer.decodeStatus(cmd(ByIdCommandServer.Op.GET_CHILDREN_BY_ID, root));
        PsiElement rootElem = executor.registry().get(root);
        com.intellij.lang.ASTNode rootAst = rootElem.getNode();
        int astChildCount = 0;
        for (com.intellij.lang.ASTNode c = rootAst.getFirstChildNode(); c != null; c = c.getTreeNext()) astChildCount++;
        assertEquals("children count via command == real AST", astChildCount, kids.length);
        for (long kid : kids) {
            assertEquals("getParentById via command", root, one(ByIdCommandServer.Op.GET_PARENT_BY_ID, kid));
        }
        assertEquals("getFirstChildById via command",
                executor.registry().idOf(rootAst.getFirstChildNode().getPsi()),
                one(ByIdCommandServer.Op.GET_FIRST_CHILD_BY_ID, root));
        assertEquals("getContainingFileById via command", root, one(ByIdCommandServer.Op.GET_CONTAINING_FILE_BY_ID, kids[0]));
        System.out.println("[REAL-EXEC] OK navigation: children=" + kids.length);
    }

    /** 2. goto declaration：resolveById 经命令帧命中真实引用，decl 是真实 PROPERTY。 */
    public void testResolveCommandOnRealTree() throws Exception {
        load();
        long vBar = idOfText("bar");
        assertNotEquals("VALUE bar id", PsiHandleRegistry.NULL_ID, vBar);
        long decl = one(ByIdCommandServer.Op.RESOLVE_BY_ID, vBar);
        assertNotEquals("resolve returns handle", PsiHandleRegistry.NULL_ID, decl);
        // 声明端必须是真实 PSI 元素（假表给不出这些）
        PsiElement declElem = executor.registry().get(decl);
        assertTrue("decl is real SimplePropertyElement", declElem instanceof SimplePropertyElement);
        assertEquals("decl name bar", "bar", ((SimplePropertyElement) declElem).getName());
        System.out.println("[REAL-EXEC] OK resolve: VALUE#" + vBar + " -> PROPERTY#" + decl);
    }

    /** 3. find usages：getReferencesById 经命令帧返回引用 id[]，逐条 resolve 回声明。 */
    public void testReferencesCommandOnRealTree() throws Exception {
        load();
        long vBar = idOfText("bar");
        long decl = one(ByIdCommandServer.Op.RESOLVE_BY_ID, vBar);
        long[] refs = ByIdCommandServer.decodeStatus(cmd(ByIdCommandServer.Op.GET_REFERENCES_BY_ID, decl));
        assertTrue("has references", refs.length > 0);
        for (long r : refs) {
            assertEquals("ref resolves back to decl", decl, one(ByIdCommandServer.Op.RESOLVE_BY_ID, r));
        }
        // isReferenceToById 命令帧
        long isRef = one(ByIdCommandServer.Op.IS_REFERENCE_TO_BY_ID, refs[0], decl);
        assertEquals("isReferenceToById true", 1L, isRef);
        System.out.println("[REAL-EXEC] OK references: decl#" + decl + " refs=" + refs.length);
    }

    /** 4. 读锁：真实 executor 的每次 byId 调用都在 IDEA 读锁内（假表无此约束）。 */
    public void testReadLockEnforced() throws Exception {
        load();
        long vBar = idOfText("bar");
        one(ByIdCommandServer.Op.RESOLVE_BY_ID, vBar);
        assertTrue("byId call observed inside IDEA read lock", executor.isReadLockObserved());
        System.out.println("[REAL-EXEC] OK read-lock observed on byId dispatch");
    }
}
