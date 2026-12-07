package dev.remotepsi.psi;
import static org.junit.Assert.*;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Phase 8：多文件并发隔离压测。
 *
 * <p>沿用 R21 的真实 IDE 插件加载 + 物理 VFS 文件 + 平台 FileViewProvider，
 * 把 8 个不同 Snapshot 绑定到 8 个 .rpsi 文件，再由 8 个线程并发调用
 * PsiManager.findFile 并交叉读取文本/语言/VFS/命名元素。目标是确认平台缓存
 * 不串用、并发读取下 PSI 身份与内容一致。
 *
 * <p>测试类仍不直接引用插件实现类，全部通过插件 ClassLoader + 平台接口访问。
 */
public class Phase8ConcurrencyTest extends BasePlatformTestCase {
    private static final String SNAPS_PROPERTY = "remote.psi.phase8.snapshots";
    private static final String PLUGIN_ID = "dev.remotepsi.runtime";
    private static final String DEFAULT_SNAPSHOTS =
            "/workspace/remote-psi/integration/snapshots/snapshot-6101.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6102.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6103.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6104.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6105.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6106.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6107.bin,"
                    + "/workspace/remote-psi/integration/snapshots/snapshot-6108.bin";

    private ClassLoader pluginLoader;
    private Class<?> bridgeClass;
    private Object bridge;
    private Object noopRpc;
    private final List<Object> readers = new ArrayList<>();
    private final List<VirtualFile> files = new ArrayList<>();
    private final List<String> expectedTexts = new ArrayList<>();

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pluginLoader = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID)).getPluginClassLoader();
        assertNotNull("plugin classloader", pluginLoader);
        bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
        bridge = getProject().getService(bridgeClass);
        noopRpc = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient")
                .getField("NOOP").get(null);

        String raw = System.getProperty(SNAPS_PROPERTY, DEFAULT_SNAPSHOTS);
        String[] paths = raw.split(",");
        assertTrue("phase8 snapshots: " + raw, paths.length >= 4);

        Set<String> texts = new HashSet<>();
        for (int i = 0; i < paths.length; i++) {
            Object reader = openPluginReader(Path.of(paths[i].trim()));
            readers.add(reader);
            String text = sourceText(reader);
            assertTrue("distinct snapshot source #" + i, texts.add(text));
            expectedTexts.add(text);

            VirtualFile file = physicalFile("phase8-" + i + "-", ".rpsi");
            files.add(file);
            bind(file, reader);
        }
    }

    @Override
    protected void tearDown() throws Exception {
        if (bridgeClass != null && bridge != null) {
            for (VirtualFile file : files) {
                if (file != null) bridgeClass.getMethod("unbind", VirtualFile.class).invoke(bridge, file);
            }
        }
        for (Object reader : readers) {
            if (reader != null) reader.getClass().getMethod("close").invoke(reader);
        }
        for (VirtualFile file : files) deletePhysical(file);
        super.tearDown();
    }

    /** 8 线程 * 12 轮并发 findFile + 内容/身份/命名元素交叉校验。 */
    public void testConcurrentFindFileIsolation() throws Exception {
        int threadCount = Math.min(8, files.size());
        int rounds = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        List<Future<Void>> futures = new ArrayList<>();
        for (int t = 0; t < threadCount; t++) {
            final int thread = t;
            futures.add(pool.submit((Callable<Void>) () -> {
                for (int r = 0; r < rounds; r++) {
                    final int i = (thread + r * 3) % files.size();
                    ApplicationManager.getApplication().runReadAction(() -> {
                        PsiManager manager = getPsiManager();
                        PsiFile psi = manager.findFile(files.get(i));
                        check(psi != null, "findFile #" + i + " returned null");
                        check(psi == manager.findFile(files.get(i)), "view provider cache identity #" + i);
                        check(expectedTexts.get(i).equals(psi.getText()), "snapshot text #" + i);
                        check(files.get(i).equals(psi.getVirtualFile()), "virtual file #" + i);
                        check("RemotePSI".equals(psi.getViewProvider().getBaseLanguage().getID()),
                                "base language #" + i);
                        check(psi.isValid(), "psi valid #" + i);
                        check(!PsiTreeUtil.findChildrenOfType(psi, PsiNamedElement.class).isEmpty(),
                                "named elements #" + i);
                    });
                }
                return null;
            }));
        }
        for (Future<Void> f : futures) f.get();
        pool.shutdown();
        System.out.println("  PASS  concurrent findFile isolation: " + threadCount
                + " threads x " + rounds + " rounds x " + files.size() + " files");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private Object openPluginReader(Path path) throws Exception {
        Class<?> c = pluginLoader.loadClass("dev.remotepsi.reader.SnapshotReader");
        return c.getMethod("open", Path.class).invoke(null, path);
    }

    private String sourceText(Object reader) throws Exception {
        return (String) reader.getClass().getMethod("sourceText").invoke(reader);
    }

    private void bind(VirtualFile file, Object reader) throws Exception {
        Class<?> rpcClass = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient");
        bridgeClass.getMethod("bind", VirtualFile.class, reader.getClass(), rpcClass)
                .invoke(bridge, file, reader, noopRpc);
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
            java.nio.file.Files.deleteIfExists(Path.of(vf.getPath()));
        } catch (Exception ignored) { }
    }
}
