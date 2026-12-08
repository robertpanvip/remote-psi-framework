// 运行时 byId 树服务测试：RealPsiByIdExecutor 已从 test 提升为 applicationService，
// 本测试验证服务的 bind/dispatch/rebind/unbind 全链路走真实原生 PSI 树。
package org.intellij.sdk.language;

import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.ByIdCommandServer;
import dev.remotepsi.psi.ByidTreeService;
import org.intellij.sdk.language.semantic.PsiHandleRegistry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class ByidTreeServiceTest extends BasePlatformTestCase {
    private static final long DOC = 9001L;
    private com.intellij.openapi.application.AccessToken logToken;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = PsiBuilderNativeAstTest.installNoiseFilter();
    }

    @Override protected void tearDown() throws Exception {
        GoDrivenFixture.dispose();
        if (logToken != null) logToken.finish();
        super.tearDown();
    }

    private PsiFile buildTree() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        NativeBuildProtocol protocol = NativeBuildProtocol.parse(
                new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8));
        return GoDrivenFixture.createFile(getProject(), protocol);
    }

    private long[] dispatch(ByidTreeService svc, int op, long... args) {
        byte[] resp = svc.dispatch(DOC, ByIdCommandServer.encodeRequest(op, args));
        assertEquals("status 0", 0, ByIdCommandServer.responseStatus(resp));
        return ByIdCommandServer.decodeStatus(resp);
    }

    public void testServiceBindDispatchRebindUnbind() throws Exception {
        ByidTreeService svc = new ByidTreeService(); // 直接实例化（非 IDEA 容器），等价运行时行为

        // 未绑定：dispatch 返回错误帧
        byte[] err = svc.dispatch(DOC, ByIdCommandServer.encodeRequest(ByIdCommandServer.Op.GET_PARENT_BY_ID, 4));
        assertEquals("unbound status 1", 1, ByIdCommandServer.responseStatus(err));

        // 绑定真实树
        long root = svc.bind(DOC, buildTree());
        assertEquals("root id 0", 0L, root);
        assertEquals("one document bound", 1, svc.boundDocumentCount());
        assertNotNull("executor bound", svc.executor(DOC));
        assertNotNull("file bound", svc.file(DOC));

        // 经服务路由发命令（走真实树）
        long[] kids = dispatch(svc, ByIdCommandServer.Op.GET_CHILDREN_BY_ID, root);
        assertTrue("root has children via service", kids.length > 0);
        for (long kid : kids) {
            assertEquals("getParentById via service", root, dispatch(svc, ByIdCommandServer.Op.GET_PARENT_BY_ID, kid)[0]);
        }

        // 换代 rebind：新树仍是 15 句柄的真实树，服务仍可用
        long root2 = svc.rebind(DOC, buildTree());
        assertEquals("rebound root 0", 0L, root2);
        assertEquals("still one document", 1, svc.boundDocumentCount());
        assertTrue("dispatch still works after rebind",
                dispatch(svc, ByIdCommandServer.Op.GET_CHILDREN_BY_ID, root2).length > 0);
        System.out.println("[SVC] OK bind/dispatch/rebind on real PSI tree");

        // 解绑
        svc.unbind(DOC);
        assertEquals("zero bound", 0, svc.boundDocumentCount());
        assertNull("executor gone", svc.executor(DOC));
        assertEquals("dispatch error after unbind", 1,
                ByIdCommandServer.responseStatus(svc.dispatch(DOC, ByIdCommandServer.encodeRequest(1, 0))));
        System.out.println("[SVC] OK unbind");
    }
}
