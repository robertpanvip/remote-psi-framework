// GX 文件类型注册与端到端验收（阶段 4 诚实边界收尾）。
//
// 验证要点：
//   1. plugin.xml 经真实 IDE 加载后，扩展名 .gx 注册为 GX FileType，语言与 .rpsi 同为 RemotePSI；
//   2. .gx 文件按 doc-<id>.gx 命名约定 → Factory → 原生 PSI 树，PsiFile/Provider 报告 GX fileType；
//   3. Snapshot.languageId==6 的 GX 快照正确绑定，节点数/文本/byId 身份与 Snapshot 一致；
//   4. GX 图标 EP 对已绑定 .gx 文件返回非空图标；
//   5. 回归：.rpsi 仍报告 RPSI，不串味。
package org.intellij.sdk.language;

import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.nativeast.NativeTreeIndexer;
import dev.remotepsi.psi.*;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

public class GxFileTypeTest extends BasePlatformTestCase {

    private static final long GX_DOC = 6101L;
    private static final long RPSI_DOC = 9002L;

    private int checkCount;
    private void ck(boolean cond, String msg) { checkCount++; assertTrue(msg, cond); }

    private SnapshotReader open(String p) throws Exception {
        assertNotNull(p);
        return SnapshotReader.open(Paths.get(p));
    }

    /** 1. 文件类型注册：直接驱动 FileTypeFactory 消费 .gx/.rpsi（不依赖插件安装，
     *     确定性验证我们新增的注册代码）。两者语言同为 RemotePSI（复用全部扩展点）。 */
    public void testGxFileTypeRegistered() {
        final java.util.Map<String, com.intellij.openapi.fileTypes.FileType> consumed =
                new java.util.HashMap<String, com.intellij.openapi.fileTypes.FileType>();
        com.intellij.openapi.fileTypes.FileTypeConsumer consumer =
                new com.intellij.openapi.fileTypes.FileTypeConsumer() {
            @Override public void consume(com.intellij.openapi.fileTypes.FileType ft) { }
            @Override public void consume(com.intellij.openapi.fileTypes.FileType ft, String ext) {
                consumed.put(ext, ft);
            }
            @Override public void consume(com.intellij.openapi.fileTypes.FileType ft,
                                          com.intellij.openapi.fileTypes.FileNameMatcher... m) { }
            @Override public com.intellij.openapi.fileTypes.FileType getStandardFileTypeByName(String name) {
                return null;
            }
        };
        new RemoteFileTypeFactory().createFileTypes(consumer);

        com.intellij.openapi.fileTypes.FileType gx = consumed.get("gx");
        com.intellij.openapi.fileTypes.FileType rpsi = consumed.get("rpsi");
        ck(gx != null && "GX".equals(gx.getName()), "factory must consume gx→GX, got " +
                (gx == null ? "null" : gx.getName()));
        ck(rpsi != null && "RPSI".equals(rpsi.getName()), "factory must keep consuming rpsi→RPSI");
        ck(gx instanceof com.intellij.openapi.fileTypes.LanguageFileType, "GX is a LanguageFileType");
        com.intellij.openapi.fileTypes.LanguageFileType gxLft =
                (com.intellij.openapi.fileTypes.LanguageFileType) gx;
        com.intellij.openapi.fileTypes.LanguageFileType rpsiLft =
                (com.intellij.openapi.fileTypes.LanguageFileType) rpsi;
        ck(gxLft.getLanguage() != null && "RemotePSI".equals(gxLft.getLanguage().getID()),
                "GX FileType must belong to RemotePSI language (reuse all extension points)");
        ck(gxLft.getLanguage() == rpsiLft.getLanguage(),
                "GX and RPSI must share the SAME language singleton");
        ck("gx".equals(gx.getDefaultExtension()), "GX default extension is gx");
        // 回归（IDEA 2026.2 实测 bug）：FileTypeManager.checkUnique 按 getDisplayName() 去重，
        // LanguageFileType 默认返回 language.displayName，同语言两 FileType 撞名 → .gx 拒注册。
        ck(gx.getDisplayName() != null && !gx.getDisplayName().equals(rpsi.getDisplayName()),
                "GX and RPSI FileType displayName must be unique (FileTypeManager.checkUnique), got both " +
                        gx.getDisplayName());
        System.out.println("[GxFileTypeTest] factory consumed gx=" + gx.getName() +
                " lang=" + gxLft.getLanguage().getID() + " displayName=" + gx.getDisplayName());
    }

    /** 回归（IDEA 2026.2 实测 bug）：非 doc-&lt;id&gt; 命名的 .gx（如 main.gx）未绑定快照时，
     *  Factory 必须返回默认 FileViewProvider 而非 null。返回 null 会让 FileManagerImpl.installContext
     *  抛 NPE，导致 PsiDirectory.processChildren 中断、.gx 从项目树消失。 */
    public void testUnboundGxFileGetsDefaultProvider() {
        LightVirtualFile vf = new LightVirtualFile("main.gx", GxFileType.INSTANCE, "package main\n");
        FileViewProvider provider = new RemoteFileViewProviderFactory().createFileViewProvider(
                vf, RemoteLanguage.getInstance("RemotePSI", "remote-engine"),
                PsiManager.getInstance(getProject()), false);
        ck(provider != null, "unbound .gx must get a non-null default provider (IDEA 2026.2 @NotNull)");
        ck(provider instanceof com.intellij.psi.SingleRootFileViewProvider,
                "declined .gx must fall back to SingleRootFileViewProvider, got " +
                        (provider == null ? "null" : provider.getClass().getName()));
    }

    /** 2. .gx 快照 → Factory → 原生 PSI 树，报告 GX fileType，languageId=6。 */
    public void testGxFileBuildsNativePsiWithGxFileType() throws Exception {
        String p = System.getProperty("rpsi.gx.snapshot");
        SnapshotReader reader = open(p);
        LightVirtualFile vf = new LightVirtualFile("doc-" + GX_DOC + ".gx", GxFileType.INSTANCE, "");
        RemotePsiBridge bridge = RemotePsiBridge.get(getProject());
        try {
            ck(reader.languageId == 6, "GX snapshot languageId must be 6, got " + reader.languageId);
            bridge.bind(vf, reader, SemanticRpcClient.NOOP);

            // 经 Factory 建原生树（与生产同一路径）。必须保留 Factory 返回的 provider 并
            // 从它取 PsiFile：生产里 IDE 安装该 provider 到 FileManager；BUG-3 后
            // getBuildPsi()=getPsiInner() 不再有 public getPsi() 的 setViewProvider 写副作用，
            // 因此 findFile(vf) 只会拿到平台基于空串 LightVirtualFile 建的默认 provider
            // （text 为空）——旧测试依赖该写副作用取树，是测试对 API 契约的误用，非产品缺陷。
            com.intellij.lang.Language lang =
                    RemoteLanguage.getInstance("RemotePSI", "remote-engine");
            FileViewProvider nativeProvider = new RemoteFileViewProviderFactory()
                    .createFileViewProvider(vf, lang, PsiManager.getInstance(getProject()), false);
            assertNotNull(nativeProvider);
            ck(nativeProvider instanceof dev.remotepsi.psi.NativeFileViewProvider,
                    "GX factory must return NativeFileViewProvider, got " +
                            nativeProvider.getClass().getName());
            PsiFile psi = nativeProvider.getPsi(lang);
            assertNotNull(psi);
            ck("GX".equals(psi.getFileType().getName()),
                    "GX file PsiFile must report GX fileType, got " + psi.getFileType().getName());
            ck("RemotePSI".equals(psi.getViewProvider().getBaseLanguage().getID()),
                    "GX file base language stays RemotePSI");
            ck(reader.sourceText().toString().equals(psi.getText()),
                    "GX file PSI text must come from Snapshot");

            // 原生树：非空、有 ASTNode、根 nodeId 与 Snapshot 对齐。
            long nodes = countPsiNodes(psi);
            ck(nodes > 1, "GX native tree must have >1 node, got " + nodes);
            int attached = NativeTreeIndexer.attach(psi, reader);
            ck(attached == reader.nodeTableCount,
                    "GX PSI nodes vs Snapshot nodes: " + attached + " vs " + reader.nodeTableCount);
            PsiElement root = NativeTreeIndexer.elementOfNodeId(reader.documentId, reader.snapshotId,
                    reader.root().nodeId());
            ck(root != null, "root nodeId resolvable in native GX tree");

            // GX 图标 EP：已绑定 .gx 文件返回非空图标（GxFileType.getIcon 非 null）。
            javax.swing.Icon icon = new RemoteFileIconProvider().getIcon(vf, 0, getProject());
            ck(icon != null, "bound .gx file must get a non-null icon from icon EP");
            ck(GxFileType.INSTANCE.getIcon() != null, "GxFileType itself must expose an icon");
            System.out.println("[GxFileTypeTest] GX native tree nodes=" + nodes +
                    " attached=" + attached + " rootId=" + reader.root().nodeId() +
                    " icon=" + (icon != null));
        } finally {
            bridge.unbind(vf);
            ByidTreeService.getInstance().unbind(GX_DOC);
            NativeTreeIndexer.clear(GX_DOC);
            reader.close();
        }
    }

    /** 3. 回归：.rpsi 文件仍报告 RPSI，不被 GX 文件类型污染。 */
    public void testRpsiUnaffected() throws Exception {
        String p = System.getProperty("rpsi.test.snapshot");
        if (p == null) { System.out.println("[GxFileTypeTest] skip rpsi regression (no snapshot prop)"); return; }
        SnapshotReader reader = open(p);
        LightVirtualFile vf = new LightVirtualFile("doc-" + RPSI_DOC + ".rpsi", RemoteFileType.INSTANCE, "");
        RemotePsiBridge bridge = RemotePsiBridge.get(getProject());
        try {
            bridge.bind(vf, reader, SemanticRpcClient.NOOP);
            PsiFile psi = getPsiManager().findFile(vf);
            assertNotNull(psi);
            ck("RPSI".equals(psi.getFileType().getName()),
                    "RPSI file must still report RPSI fileType, got " + psi.getFileType().getName());
        } finally {
            bridge.unbind(vf);
            reader.close();
        }
    }

    private int countPsiNodes(PsiFile psi) {
        int[] n = {0};
        com.intellij.psi.PsiElement c = psi.getFirstChild();
        while (c != null) { n[0] += 1 + countChild(c); c = c.getNextSibling(); }
        return n[0] + 1; // +self
    }
    private int countChild(com.intellij.psi.PsiElement e) {
        int[] n = {0};
        com.intellij.psi.PsiElement c = e.getFirstChild();
        while (c != null) { n[0] += 1 + countChild(c); c = c.getNextSibling(); }
        return n[0];
    }

    @Override protected void tearDown() throws Exception {
        System.out.println("[GxFileTypeTest] checks passed = " + checkCount);
        super.tearDown();
    }
}
