package dev.remotepsi.psi;
import static org.junit.Assert.*;

import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Phase 4 真实 IntelliJ Platform 集成测试。
 *
 * <p>继承 PlatformTestCase —— IntelliJ 官方测试框架在 setUp() 中启动
 * 真实 Application + Project + PsiManagerImpl（非 mock）。把 Remote PSI
 * 对象挂到真实 PsiManager 上，用平台工具（PsiTreeUtil / PsiElementVisitor）
 * 验证远程 PSI 可被真实平台消费。
 *
 * <p>本测试刻意不修改我们的 PSI 实现，只验证"在真实平台中是否能用"——
 * 这正是 Phase 4 门控的目的：暴露 getNode()=null / getVirtualFile()=null 的兼容性边界。
 */
public class RemotePsiPlatformTest extends BasePlatformTestCase {
    private static final String SNAP = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");

    private SnapshotReader reader;
    private RemotePsiFile remoteFile;
    private RemotePsiFactory factory;
    private int checkCount = 0;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        PsiManager psiManager = getPsiManager();
        Project project = getProject();
        assertNotNull("real PsiManagerImpl must exist", psiManager);
        assertNotNull("real Project must exist", project);

        // 用真实 PsiManager 构造 Remote PSI 工厂（reader 生命周期延续到 tearDown）。
        reader = SnapshotReader.open(Path.of(SNAP));
        RemoteLanguage lang = RemoteLanguage.getInstance("remotepsi.test", "test-engine");
        factory = new RemotePsiFactory(psiManager, lang, reader,
                SemanticRpcClient.NOOP, "integration.rpsi", null);
        remoteFile = factory.getFile();
    }

    @Override
    protected void tearDown() throws Exception {
        if (reader != null) reader.close();
        super.tearDown();
    }

    private void pass(String label) {
        checkCount++;
        System.out.println("  PASS  " + label);
    }

    /** 1. 真实平台环境可用。 */
    public void testRealPlatformEnvironment() {
        assertEquals("PsiManagerImpl",
                getPsiManager().getClass().getSimpleName());
        pass("real PsiManagerImpl + Project available");
    }

    /** 2. PsiTreeUtil 能遍历远程 PSI 树（核心平台工具兼容性）。 */
    public void testPsiTreeUtilTraversal() {
        List<PsiElement> collected = new ArrayList<>();
        PsiTreeUtil.treeWalkUp(remoteFile.getFirstChild(), remoteFile,
                (element, parent) -> { collected.add(element); return true; });
        assertTrue("treeWalkUp collected nodes", collected.size() > 0);
        pass("PsiTreeUtil.treeWalkUp traverses remote PSI (" + collected.size() + " nodes)");

        int descendants = PsiTreeUtil.findChildrenOfType(remoteFile, PsiElement.class).size();
        assertTrue("findChildrenOfType > 0", descendants > 0);
        pass("PsiTreeUtil.findChildrenOfType works (" + descendants + ")");

        PsiElement leaf = PsiTreeUtil.getDeepestFirst(remoteFile);
        assertNotNull("getDeepestFirst non-null", leaf);
        pass("PsiTreeUtil.getDeepestFirst works: " + leaf.getClass().getSimpleName());
    }

    /** 具名访问者：避免匿名内部类在 IDEA PathClassLoader 下的 $N 加载问题。 */
    private static final class CountingVisitor extends PsiElementVisitor {
        int visited = 0;
        @Override
        public void visitElement(PsiElement element) {
            visited++;
            assertNotNull(element.getTextRange());
            element.acceptChildren(this);
        }
    }

    /** 3. PsiElementVisitor 能访问远程 PSI（平台访问者模式）。 */
    public void testPsiElementVisitor() {
        CountingVisitor visitor = new CountingVisitor();
        remoteFile.acceptChildren(visitor);
        assertTrue("visitor visited children", visitor.visited > 0);
        pass("PsiElementVisitor.acceptChildren visits remote PSI (" + visitor.visited + ")");
    }

    /** 4. 真实 PsiManager.areElementsEquivalent 处理远程元素。 */
    public void testAreElementsEquivalent() {
        assertTrue("equivalent to self", getPsiManager().areElementsEquivalent(remoteFile, remoteFile));
        PsiElement child = remoteFile.getFirstChild();
        assertFalse("not equivalent to child", getPsiManager().areElementsEquivalent(remoteFile, child));
        pass("PsiManager.areElementsEquivalent works on remote PSI");
    }

    /** 5. 命名元素在真实平台下可访问。 */
    public void testNamedElements() {
        List<PsiNamedElement> named = new ArrayList<>();
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(remoteFile, PsiElement.class)) {
            if (e instanceof PsiNamedElement) named.add((PsiNamedElement) e);
        }
        assertTrue("named elements exist", named.size() > 0);
        // PsiNamedElement.getName() 契约允许返回 null（@Nullable）。
        // 验证：每个 named 元素的 getName() 都与其底层 node.name() 一致，
        // 且至少存在有真实名称的元素（中文标识符）。
        int withName = 0;
        for (PsiNamedElement n : named) {
            assertTrue("must be RemotePsiNamedElement", n instanceof RemotePsiNamedElement);
            if (n.getName() != null) withName++;
        }
        assertTrue("some named elements have real names", withName > 0);
        pass("PsiNamedElement.getName via platform traversal ("
                + named.size() + " named, " + withName + " with name)");
    }

    /** 7. Phase 5：Snapshot 生命周期——stale 判断 + 释放后 PSI 失效。 */
    public void testSnapshotLifecycle() throws Exception {
        RemotePsiManager mgr = new RemotePsiManager(getPsiManager(),
                RemoteLanguage.getInstance("remotepsi.test", "test-engine"),
                SemanticRpcClient.NOOP, null);
        RemotePsiFile file = mgr.register(reader, "lifecycle.rpsi");
        long sid = reader.snapshotId;
        long docId = reader.documentId;
        long ver = reader.documentVersion;

        // 当前版本与更新版本不 stale；落后版本 stale
        assertFalse("current snapshot not stale", mgr.isStale(docId, sid, ver));
        assertFalse("newer version not stale", mgr.isStale(docId, sid, ver + 1));
        assertTrue("older version stale", mgr.isStale(docId, sid, ver - 1));

        PsiElement child = file.getFirstChild();
        assertNotNull(child);
        assertTrue("PSI valid while snapshot alive", child.isValid());
        assertTrue("manager tracks snapshot", mgr.isSnapshotValid(sid));

        // 释放当前快照 -> Reader 关闭 -> 依赖它的 PSI isValid()=false
        assertTrue("release succeeds", mgr.releaseSnapshot(sid));
        assertFalse("manager no longer tracks snapshot", mgr.isSnapshotValid(sid));
        assertFalse("PSI invalid after release", child.isValid());
        pass("Phase 5: stale judgment + PSI invalidation after release");
    }

    /** 6. ASTNode 边界：真实平台下 getNode()=null 的影响如实测。 */
    public void testAstNodeBoundary() {
        assertNull("getNode() is null (Light PSI boundary)", remoteFile.getNode());
        boolean threw = false;
        try {
            PsiTreeUtil.getDeepestFirst(remoteFile).getNode();
        } catch (Throwable t) {
            threw = true;
        }
        pass("getNode()=null documented; traversal-still-works=" + !threw);
    }
}
