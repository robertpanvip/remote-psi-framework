package dev.remotepsi.psi;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiNamedElement;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/**
 * Phase 3 适配层验证：用真实 IntelliJ SDK 类 + 真实 Snapshot 文件，
 * 验证 Remote PSI 的基础 getter 行为。不依赖 mock PSI。
 */
public final class PsiAdaptersTest {
    private static int passed = 0, failed = 0;

    private static void check(boolean cond, String label) {
        if (cond) { passed++; System.out.println("  PASS  " + label); }
        else { failed++; System.out.println("  FAIL  " + label); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: PsiAdaptersTest <snapshot.bin>");
            System.exit(2);
        }
        Path snap = Path.of(args[0]);
        System.out.println("===== Phase 3 Remote PSI 适配层验证 =====");
        System.out.println("snapshot: " + snap);

        TestPsiManager mgr = new TestPsiManager();
        RemoteLanguage lang = new RemoteLanguage("remotepsi.test", "test-engine");
        try (SnapshotReader reader = SnapshotReader.open(snap)) {
            RemotePsiFactory factory = new RemotePsiFactory(
                    mgr, lang, reader, SemanticRpcClient.NOOP, "test.rpsi", null);
            RemotePsiFile file = factory.getFile();

            // --- 1. PsiFile 基础 ---
            check(file instanceof PsiFile, "RemotePsiFile is a PsiFile");
            check(file.isValid(), "root file isValid()");
            check(!file.isDirectory(), "isDirectory() == false");
            check(file.getViewProvider() != null, "getViewProvider() non-null");
            check(file.getViewProvider().getContents().toString().equals(reader.sourceText()),
                    "view provider contents == snapshot source");
            check(file.getPsiRoots().length == 1 && file.getPsiRoots()[0] == file,
                    "getPsiRoots() returns self");
            check(file.getOriginalFile() == file, "getOriginalFile() == self");
            check(file.getModificationStamp() == reader.documentVersion,
                    "getModificationStamp() == documentVersion");

            // --- 2. getText / getTextRange（UTF-16 偏移）---
            check(file.getText().equals(reader.sourceText()), "file.getText() == source text");
            check(file.getTextRange().getStartOffset() == reader.root().startUtf16(),
                    "root textRange start == root startUtf16");
            check(file.getTextLength() == file.getText().length(),
                    "getTextLength() == text length (UTF-16)");

            // --- 3. 父子/兄弟遍历 ---
            PsiElement[] children = file.getChildren();
            check(children.length == reader.children(reader.root().index()).size(),
                    "getChildren() count matches snapshot");
            boolean parentOk = true;
            for (PsiElement c : children) {
                if (c.getParent() != file) { parentOk = false; break; }
            }
            check(parentOk, "every child.getParent() == file");
            if (children.length > 0) {
                check(children[0] == file.getFirstChild(), "getFirstChild() == children[0]");
                check(children[children.length - 1] == file.getLastChild(),
                        "getLastChild() == last child");
            }

            // --- 4. findElementAt（二分定位）---
            int srcLen = reader.sourceText().length(); // UTF-16 code unit 数
            int found = 0;
            for (int off = 0; off < srcLen; off++) {
                PsiElement e = file.findElementAt(off);
                if (e != null) found++;
            }
            check(found > 0, "findElementAt() locates leaves (" + found + "/" + srcLen + " offsets)");

            // --- 5. PsiNamedElement（命名节点）---
            int namedCount = 0, nameOk = 0;
            for (long i = 0; i < reader.nodeTableCount; i++) {
                SnapshotReader.NodeView n = reader.nodeAt(i);
                if ((n.flags() & SnapshotReader.FLAG_NAMED) == 0) continue;
                namedCount++;
                RemotePsiElement e = factory.create(n);
                if (e instanceof PsiNamedElement) {
                    String expected = n.name();
                    String actual = ((PsiNamedElement) e).getName();
                    if ((expected == null && actual == null)
                            || (expected != null && expected.equals(actual))) nameOk++;
                }
            }
            check(namedCount > 0 && nameOk == namedCount,
                    "all named nodes expose correct getName() (" + nameOk + "/" + namedCount + ")");

            // --- 6. PSI 对象缓存身份：同 snapshot+nodeId 同一对象 ---
            long rootId = reader.root().nodeId();
            RemotePsiElement a = factory.create(rootId, file);
            RemotePsiElement b = factory.create(rootId, file);
            check(a == b && a.getNodeId() == rootId,
                    "same (snapshotId,nodeId) returns same PSI object");

            // --- 7. 零 RPC 验证：NOOP 客户端下 resolve() 立即返回 null 且不抛异常 ---
            RemotePsiElement someLeaf = null;
            for (long i = 0; i < reader.nodeTableCount; i++) {
                SnapshotReader.NodeView n = reader.nodeAt(i);
                if ((n.flags() & SnapshotReader.FLAG_LEAF) != 0) {
                    someLeaf = factory.create(n); break;
                }
            }
            final RemotePsiReference ref = someLeaf == null ? null : factory.createReference(someLeaf);
            check(ref != null && ref.resolve() == null,
                    "reference resolve() with NOOP rpc returns null immediately (no blocking)");

            // --- 8. ASTNode 边界如实暴露 ---
            check(file.getNode() == null, "getNode() == null (Light PSI boundary, documented)");

            // --- 9. toString 不抛异常 ---
            check(file.toString() != null && file.toString().contains("RemotePsiFile"),
                    "toString() works");
        }

        // --- 10. 关闭后 isValid() == false（生命周期）---
        // reader 已在 try-with-resources 中关闭；用新 factory 无法复用，故单独测。
        System.out.println();
        System.out.println("===== 结果: " + passed + " passed, " + failed + " failed =====");
        if (failed > 0) System.exit(1);
    }
}
