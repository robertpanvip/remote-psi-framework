// PSI API 覆盖矩阵补齐验收（docs/20 §9 批次 4–5）：生产树上的 typeId 过滤测试。
//
// Simple 测试树的 elementType 无数字 typeId（typeIdOf 恒 -1），无法测 typeId 过滤；
// 本类走硬切生产路径：Go Snapshot → Factory → 原生树（elementType "TYPE_<id>"），
// 经 ByidTreeService.dispatch 发命令帧，验证按数字 typeId 的过滤/关系方法。
// typeId 常量见 runtime-go/tree/nodeid.go：1=FILE 2=FUNCTION 3=PARAM_LIST 4=PARAM 5=BLOCK 6=RETURN 7=IDENTIFIER。
package org.intellij.sdk.language;

import com.intellij.psi.PsiManager;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.*;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

public class PsiApiTypeFilterTest extends BasePlatformTestCase {
    private static final long DOC = 9007L;
    private static final long TYPE_FILE = 1L, TYPE_FUNCTION = 2L, TYPE_IDENTIFIER = 7L;

    private SnapshotReader reader;
    private RemotePsiBridge bridge;
    private LightVirtualFile vf;

    @Override protected void setUp() throws Exception { super.setUp(); }
    @Override protected void tearDown() throws Exception {
        if (bridge != null && vf != null) bridge.unbind(vf);
        ByidTreeService.getInstance().unbind(DOC);
        if (reader != null) reader.close();
        super.tearDown();
    }

    private long load() throws Exception {
        String p = System.getProperty("rpsi.test.snapshot");
        assertNotNull("need -Drpsi.test.snapshot", p);
        reader = SnapshotReader.open(Paths.get(p));
        vf = new LightVirtualFile("doc-" + DOC + ".rpsi", RemoteFileType.INSTANCE, "");
        bridge = RemotePsiBridge.get(getProject());
        bridge.bind(vf, reader, SemanticRpcClient.NOOP);
        new RemoteFileViewProviderFactory().createFileViewProvider(
                vf, RemoteLanguage.getInstance("RemotePSI", "remote-engine"),
                PsiManager.getInstance(getProject()), false);
        return reader.root().nodeId();
    }

    private byte[] cmd(int op, long... args) {
        byte[] resp = ByidTreeService.getInstance().dispatch(
                DOC, ByIdCommandServer.encodeRequest(op, args));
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
    private boolean contains(long[] arr, long v) {
        for (long x : arr) if (x == v) return true;
        return false;
    }

    public void testTypeFilteredMethodsOnProductionTree() throws Exception {
        long root = load();
        assertFalse("root nodeId valid", root == -1L);

        // instanceOf：根节点 typeId = TYPE_FILE = 1
        assertEquals("root instanceOf FILE", 1L,
                one(ByIdCommandServer.Op.INSTANCE_OF_BY_ID, root, TYPE_FILE));
        assertEquals("root instanceOf FUNCTION false", 0L,
                one(ByIdCommandServer.Op.INSTANCE_OF_BY_ID, root, TYPE_FUNCTION));

        // findChildOfType：root 下应能找到 FUNCTION（typeId=2）
        long func = one(ByIdCommandServer.Op.FIND_CHILD_OF_TYPE_BY_ID, root, TYPE_FUNCTION);
        assertFalse("found FUNCTION child", func == -1L);
        assertEquals("found element is FUNCTION", 1L,
                one(ByIdCommandServer.Op.INSTANCE_OF_BY_ID, func, TYPE_FUNCTION));

        // getChildrenOfType：所有 FUNCTION 后代，应包含 findChildOfType 的结果
        long[] funcs = many(ByIdCommandServer.Op.GET_CHILDREN_OF_TYPE_BY_ID, root, TYPE_FUNCTION);
        assertTrue("has functions", funcs.length > 0);
        assertTrue("findChildOfType in childrenOfType", contains(funcs, func));
        assertEquals("countChildrenOfType", funcs.length,
                (int) one(ByIdCommandServer.Op.COUNT_CHILDREN_OF_TYPE_BY_ID, root, TYPE_FUNCTION));

        // getParentOfType：IDENTIFIER 沿 parent 链应找到 FUNCTION
        long ident = one(ByIdCommandServer.Op.FIND_CHILD_OF_TYPE_BY_ID, root, TYPE_IDENTIFIER);
        assertFalse("found IDENTIFIER", ident == -1L);
        long funcParent = one(ByIdCommandServer.Op.GET_PARENT_OF_TYPE_BY_ID, ident, TYPE_FUNCTION, 0L);
        assertFalse("IDENTIFIER has FUNCTION ancestor", funcParent == -1L);
        assertEquals("parentOfType result is FUNCTION", 1L,
                one(ByIdCommandServer.Op.INSTANCE_OF_BY_ID, funcParent, TYPE_FUNCTION));
        assertEquals("nonStrictParentOfType", funcParent,
                one(ByIdCommandServer.Op.GET_NON_STRICT_PARENT_OF_TYPE_BY_ID, ident, TYPE_FUNCTION));
        assertEquals("topmostParentOfType", funcParent,
                one(ByIdCommandServer.Op.GET_TOPMOST_PARENT_OF_TYPE_BY_ID, ident, TYPE_FUNCTION));

        // treeWalkUp：IDENTIFIER 沿链收集 FUNCTION 祖先
        long[] walked = many(ByIdCommandServer.Op.TREE_WALK_UP_BY_ID, ident, TYPE_FUNCTION);
        assertTrue("treeWalkUp found FUNCTION", contains(walked, funcParent));

        // findChildrenOfAnyType：FUNCTION 或 IDENTIFIER 的后代集合应含两者
        long[] any = many(ByIdCommandServer.Op.FIND_CHILDREN_OF_ANY_TYPE_BY_ID, root, TYPE_FUNCTION, TYPE_IDENTIFIER);
        assertTrue("anyType contains FUNCTION", contains(any, func));
        assertTrue("anyType contains IDENTIFIER", contains(any, ident));

        // isAncestor / getDepth：root 是 FUNCTION 的祖先
        assertEquals("root isAncestor of func", 1L,
                one(ByIdCommandServer.Op.IS_ANCESTOR_BY_ID, root, func, 1L));
        assertTrue("depth root->func >= 1", one(ByIdCommandServer.Op.GET_DEPTH_BY_ID, root, func) >= 1);

        // findElementOfClassAtOffset：从 root 偏移 0 处找 FILE 类型元素
        long atOffset = one(ByIdCommandServer.Op.FIND_ELEMENT_OF_CLASS_AT_OFFSET_BY_ID, root, 0L, TYPE_FILE, 0L);
        assertFalse("findElementOfClassAtOffset found", atOffset == -1L);

        // contextOfType：等价 parent 链语义
        assertEquals("contextOfType FUNCTION", funcParent,
                one(ByIdCommandServer.Op.GET_CONTEXT_OF_TYPE_BY_ID, ident, TYPE_FUNCTION, 0L));

        System.out.println("[TYPEFILTER] OK: funcs=" + funcs.length + " any=" + any.length
                + " funcParent=" + funcParent);
    }
}
