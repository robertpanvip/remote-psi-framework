package dev.remotepsi.psi;
import static org.junit.Assert.*;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.ExtensionPointName;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.FileViewProviderFactory;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.psi.util.PsiTreeUtil;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;

/**
 * R21：真实 IDE 插件加载 + VFS/FileViewProvider/声明导航端到端验证。
 *
 * <p>重要：扩展实现类由插件 ClassLoader 加载。本测试刻意不直接引用实现类，
 * 而是从 ClassLoader/EP 取 Class，只用平台接口断言，避免同名类误判。
 */
public class VfsPluginTest extends BasePlatformTestCase {
    private static final String SNAP1 = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");
    private static final String SNAP2 = "/workspace/remote-psi/integration/snapshots/snapshot-5002.bin";
    private static final String PLUGIN_ID = "dev.remotepsi.runtime";

    private ClassLoader pluginLoader;
    private Object reader1;
    private Object reader2;
    private VirtualFile file1;
    private VirtualFile file2;
    private int passCount;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pluginLoader = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID)).getPluginClassLoader();
        assertNotNull("plugin classloader", pluginLoader);

        reader1 = openPluginReader(Path.of(SNAP1));
        reader2 = openPluginReader(Path.of(SNAP2));

        // 必须使用真实 VFS 文件：LightVirtualFile 会绕过 fileType.fileViewProviderFactory。
        file1 = physicalFile("r21-first-", ".rpsi");
        file2 = physicalFile("r21-second-", ".rpsi");

        Object rpc1 = cachedResolveRpc();
        Object noop = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient")
                .getField("NOOP").get(null);
        bind(file1, reader1, rpc1);
        bind(file2, reader2, noop);
    }

    @Override
    protected void tearDown() throws Exception {
        if (pluginLoader != null) {
            Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
            Object bridge = getProject().getService(bridgeClass);
            if (file1 != null) bridgeClass.getMethod("unbind", VirtualFile.class).invoke(bridge, file1);
            if (file2 != null) bridgeClass.getMethod("unbind", VirtualFile.class).invoke(bridge, file2);
        }
        closePluginReader(reader1);
        closePluginReader(reader2);
        deletePhysical(file1);
        deletePhysical(file2);
        super.tearDown();
    }

    private VirtualFile physicalFile(String prefix, String suffix) throws Exception {
        Path path = java.nio.file.Files.createTempFile(prefix, suffix);
        VirtualFile vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                .refreshAndFindFileByNioFile(path);
        assertNotNull("physical VFS file: " + path, vf);
        return vf;
    }

    private void deletePhysical(VirtualFile vf) {
        if (vf == null) return;
        try {
            java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(vf.getPath()));
        } catch (Exception ignored) { }
    }

    private void pass(String label) {
        passCount++;
        System.out.println("  PASS  " + label);
    }

    private Object openPluginReader(Path path) throws Exception {
        Class<?> c = pluginLoader.loadClass("dev.remotepsi.reader.SnapshotReader");
        return c.getMethod("open", Path.class).invoke(null, path);
    }

    private String sourceText(Object reader) throws Exception {
        return (String) reader.getClass().getMethod("sourceText").invoke(reader);
    }

    private void closePluginReader(Object reader) throws Exception {
        if (reader != null) reader.getClass().getMethod("close").invoke(reader);
    }

    private void bind(VirtualFile file, Object reader, Object rpc) throws Exception {
        Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
        Object bridge = getProject().getService(bridgeClass);
        Class<?> rpcClass = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient");
        bridgeClass.getMethod("bind", VirtualFile.class, reader.getClass(), rpcClass)
                .invoke(bridge, file, reader, rpc);
    }

    /** 测试内缓存 RPC：只验证插件导航接线；语义 RPC 正确性由 Phase 7 真实 TCP 测试覆盖。 */
    private Object cachedResolveRpc() throws Exception {
        Class<?> rpcClass = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient");
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "resolve": return resolveNodeId();
                case "findUsages": return new long[0];
                case "rename": return java.lang.reflect.Array.newInstance(
                        pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient$TextEdit"), 0);
                case "toString": return "CachedResolveRpc(test)";
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                default: return null;
            }
        };
        return Proxy.newProxyInstance(pluginLoader, new Class<?>[]{rpcClass}, handler);
    }

    private Long resolveNodeId() {
        PsiFile file = getPsiManager().findFile(file1);
        if (file == null) return null;
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(file, PsiNamedElement.class)) {
            if ("甲".equals(((PsiNamedElement) e).getName())) {
                Class<?> elementClass = e.getClass();
                try {
                    return (Long) elementClass.getMethod("getNodeId").invoke(e);
                } catch (Exception ignored) { }
            }
        }
        return null;
    }

    /** 1. 真实 IDE 已从插件描述符加载三个扩展点。 */
    public void testPluginExtensionsRegistered() throws Exception {
        boolean fileType = false, provider = false, navigation = false;
        for (FileTypeFactory f : FileTypeFactory.FILE_TYPE_FACTORY_EP.getExtensionList()) {
            fileType |= "dev.remotepsi.psi.RemoteFileTypeFactory".equals(f.getClass().getName());
        }
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<FileViewProviderFactory>> ep =
                ExtensionPointName.create("com.intellij.lang.fileViewProviderFactory");
        for (com.intellij.lang.LanguageExtensionPoint<FileViewProviderFactory> bean : ep.getExtensionList()) {
            FileViewProviderFactory f = bean.getInstance();
            provider |= "dev.remotepsi.psi.RemoteFileViewProviderFactory".equals(f.getClass().getName());
        }
        for (GotoDeclarationHandler h : GotoDeclarationHandler.EP_NAME.getExtensionList()) {
            navigation |= "dev.remotepsi.psi.RemoteGotoDeclarationHandler".equals(h.getClass().getName());
        }
        assertTrue("fileTypeFactory from plugin.xml", fileType);
        assertEquals("RPSI", FileTypeManagerHolder.fileTypeByExtension("rpsi").getName());
        assertEquals("RPSI", file1.getFileType().getName());
        assertTrue("fileViewProviderFactory from plugin.xml", provider);
        assertTrue("gotoDeclarationHandler from plugin.xml", navigation);
        pass("plugin.xml extensions loaded by real IDE (3 EPs)");
    }

    /** 2. PsiManager.findFile 走 VFS + 平台 Provider 缓存，内容来自 Snapshot。 */
    public void testFindFileThroughVfs() throws Exception {
        PsiManager manager = getPsiManager();
        PsiFile psi1 = manager.findFile(file1);
        PsiFile psi2 = manager.findFile(file2);
        assertNotNull("findFile(first.rpsi)", psi1);
        assertNotNull("findFile(second.rpsi)", psi2);
        assertSame("platform caches view provider/PSI", psi1, manager.findFile(file1));
        assertEquals(sourceText(reader1), psi1.getText());
        assertEquals(sourceText(reader2), psi2.getText());
        assertSame(file1, psi1.getVirtualFile());
        assertSame(file2, psi2.getVirtualFile());
        assertEquals("RemotePSI", psi1.getViewProvider().getBaseLanguage().getID());
        pass("PsiManager.findFile + VirtualFile + Snapshot text (2 files)");
    }

    /** 3. 两个快照绑定到不同 VFS 文件，内容互不串用。 */
    public void testNoCrossFileSnapshotLeak() throws Exception {
        PsiFile psi1 = getPsiManager().findFile(file1);
        PsiFile psi2 = getPsiManager().findFile(file2);
        assertNotNull(psi1);
        assertNotNull(psi2);
        assertNotSame(psi1, psi2);
        assertFalse("distinct snapshot content",
                sourceText(reader1).equals(sourceText(reader2)));
        assertEquals(sourceText(reader1), psi1.getText());
        assertEquals(sourceText(reader2), psi2.getText());
        pass("two snapshots isolated by VirtualFile binding");
    }

    /** 4. 声明导航 EP 返回缓存解析出的目标，不触发阻塞 RPC。 */
    public void testGotoDeclarationThroughPlugin() throws Exception {
        PsiFile psi = getPsiManager().findFile(file1);
        assertNotNull(psi);
        PsiElement source = psi.findElementAt(8);
        assertNotNull("leaf at offset 8", source);
        PsiReference ref = source.getReference();
        assertNotNull("reference on identifier leaf", ref);

        PsiElement target = ref.resolve();
        assertNotNull("cached resolve target", target);
        assertEquals("resolve target text", "甲", target.getText());

        GotoDeclarationHandler handler = null;
        for (GotoDeclarationHandler h : GotoDeclarationHandler.EP_NAME.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteGotoDeclarationHandler".equals(h.getClass().getName())) {
                handler = h;
            }
        }
        assertNotNull("handler from plugin", handler);
        PsiElement[] targets = handler.getGotoDeclarationTargets(source, 8, null);
        assertNotNull("goto targets", targets);
        assertEquals(1, targets.length);
        assertSame(target, targets[0]);
        pass("goto declaration EP resolves via cached PSI reference");
    }

    /** 避免直接引用平台实现类；文件类型必须来自 IDE 已加载的插件 EP。 */
    private static final class FileTypeManagerHolder {
        static FileType fileTypeByExtension(String ext) {
            return com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                    .getFileTypeByExtension(ext);
        }
    }
}
