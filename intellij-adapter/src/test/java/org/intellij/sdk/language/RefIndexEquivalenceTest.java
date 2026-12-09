// 引用倒排索引等价性回归：懒建索引版 getReferencesById 必须与原 O(n×refs) 扫描版
// getReferencesByIdScan 对每个声明返回完全一致的引用 id[]（顺序也要一致）。
//
// 背景：docs/17 §20 点名 getReferencesById 是全树 O(n) 扫描短板；优化为世代内不可变的
// 懒建倒排索引后，必须用对拍证明语义零漂移（尤其是「同元素多引用命中同一定义去重」与
// 「NULL id / 空引用」边界）。测试 harness 复用 GoDrivenFixture 真实 PSI 树。
package org.intellij.sdk.language;

import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import org.intellij.sdk.language.semantic.PsiByIdService;
import org.intellij.sdk.language.semantic.PsiHandleRegistry;
import org.intellij.sdk.language.semantic.SemanticUtil;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;

public class RefIndexEquivalenceTest extends BasePlatformTestCase {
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
        reg.indexTree(file);
        svc = new PsiByIdService(reg, SemanticUtil::referencesFor);
    }

    /** 对每个已索引元素 id 对拍索引版与扫描版：数量与顺序完全一致。 */
    private void assertAllEquivalent() {
        int compared = 0;
        for (long id = 0; id < reg.size(); id++) {
            long[] indexed = svc.getReferencesById(id);
            long[] scanned = svc.getReferencesByIdScan(id);
            assertTrue("getReferencesById mismatch at id=" + id + ": indexed=" + Arrays.toString(indexed)
                    + " scanned=" + Arrays.toString(scanned), Arrays.equals(scanned, indexed));
            if (indexed.length > 0) compared++;
        }
        System.out.println("[REFIDX] compared " + reg.size() + " ids, " + compared + " with refs");
    }

    /** 多引用场景：bar 被多处引用，索引版必须与扫描版逐元素一致。 */
    public void testIndexEquivalentScan() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull(protoPath);
        // 协议由 run_refindex_verify.sh 用多条引用源码 emit，这里直接复用其路径。
        load();
        assertAllEquivalent();
        System.out.println("[REFIDX] OK index == scan");
    }

    /** 边界：NULL id 与越界 id 都返回空数组，索引版与扫描版一致。 */
    public void testNullAndInvalidIds() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull(protoPath);
        load();
        long[] indexedNull = svc.getReferencesById(PsiHandleRegistry.NULL_ID);
        long[] scannedNull = svc.getReferencesByIdScan(PsiHandleRegistry.NULL_ID);
        assertEquals(0, indexedNull.length);
        assertTrue("NULL id mismatch", Arrays.equals(scannedNull, indexedNull));
        long[] indexedOob = svc.getReferencesById(999999L);
        assertEquals(0, indexedOob.length);
        System.out.println("[REFIDX] OK null/invalid ids");
    }

    /** 幂等性：索引构建一次后重复查询稳定（懒建索引的世代内不可变契约）。 */
    public void testIndexStableAcrossCalls() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull(protoPath);
        load();
        for (long id = 0; id < reg.size(); id++) {
            long[] first = svc.getReferencesById(id);
            long[] second = svc.getReferencesById(id);
            assertTrue("unstable index at id=" + id, Arrays.equals(first, second));
        }
        System.out.println("[REFIDX] OK stable across calls");
    }

    /** 性能对照：同一 protocol 上，索引版查询应显著快于原始全树扫描版。
     *  用足够多轮次摊平 JIT，断言索引版总耗时 < 扫描版（不做绝对阈值，避免机器差异误报）。 */
    public void testIndexFasterThanScan() throws Exception {
        load();
        // 先各预热，触发索引构建与 JIT。
        for (long id = 0; id < reg.size(); id++) {
            svc.getReferencesById(id);
            svc.getReferencesByIdScan(id);
        }
        final int rounds = 2000;
        long sink = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++) {
            for (long id = 0; id < reg.size(); id++) sink += svc.getReferencesById(id).length;
        }
        long indexedNs = System.nanoTime() - t0;
        t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++) {
            for (long id = 0; id < reg.size(); id++) sink += svc.getReferencesByIdScan(id).length;
        }
        long scanNs = System.nanoTime() - t0;
        System.out.println("[REFIDX] perf: indexed=" + indexedNs / 1000 + "us scan=" + scanNs / 1000
                + "us speedup=" + String.format("%.1f", (double) scanNs / indexedNs) + "x sink=" + sink);
        assertTrue("index should be faster than scan", indexedNs < scanNs);
    }
}
