// 研究分支 research/pk-builder-native-ast：真实 PSI 树 executor。
//
// 上一轮跨进程探针 ByIdServerProbe 用的是「假表」（硬编码 resolve(4)=6）；
// 本类把 ByIdCommandServer.ByIdExecutor 换成一棵真实原生 PSI 树：
//   - Java 用 PsiBuilder 消费 Go 事件建树（GoDrivenFixture，docs/15）；
//   - PsiHandleRegistry 对真实树做 AST 前序遍历，前序序号即稳定 id（id 绑定）；
//   - PsiByIdService 把 getXxxById 全部 id 化（零语言代码，引用来源可注入）；
//   - 每个方法在 IDEA 读锁内执行——真实 PSI 访问必须在读线程，假表无此约束。
//
// 于是 Go 的 getXxxById 命令经 ByIdCommandServer 分发后，命中的是同一棵
// IDEA 原生 PSI 树，Hello 侧 PsiTreeUtil/PsiReference/Annotator 全部原生可用。
package org.intellij.sdk.language.semantic;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.psi.PsiFile;
import com.intellij.openapi.util.ThrowableComputable;
import dev.remotepsi.psi.ByIdCommandServer;

/** 接真实原生 PSI 树的 ByIdExecutor，取代跨进程探针里的假表。 */
public final class RealPsiByIdExecutor implements ByIdCommandServer.ByIdExecutor {
    private final PsiHandleRegistry reg;
    private final PsiByIdService svc;
    private volatile boolean readLockObserved;

    /**
     * @param file 由 Go 事件经 PsiBuilder 建出的原生 PSI 树
     * @param rp   引用来源；生产走 IDEA 标准 contributor，Simple 测试注入 SemanticUtil::referencesFor
     */
    public RealPsiByIdExecutor(PsiFile file, PsiByIdService.ReferenceProvider rp) {
        this.reg = new PsiHandleRegistry();
        this.svc = new PsiByIdService(reg, rp);
        // id 绑定：建树后对真实 PSI 树做 AST 前序遍历，前序序号即跨语言稳定 id。
        ApplicationManager.getApplication().runReadAction((Runnable) () -> reg.indexTree(file));
    }

    public PsiHandleRegistry registry() { return reg; }
    public PsiByIdService service() { return svc; }
    /** 最近一次 byId 调用是否确实发生在 IDEA 读锁内（供测试断言）。 */
    public boolean isReadLockObserved() { return readLockObserved; }
    /** 根节点 id（绑定后固定为 0）。 */
    public long boundRootId() { return 0L; }

    /** 所有 byId 方法统一在 IDEA 读锁内执行——真实 PSI 的线程约束。 */
    private <T> T read(ThrowableComputable<T, RuntimeException> body) {
        ThrowableComputable<T, RuntimeException> wrapped = () -> {
            readLockObserved = ApplicationManager.getApplication().isReadAccessAllowed();
            return body.compute();
        };
        return ApplicationManager.getApplication().runReadAction(wrapped);
    }

    @Override public long getParentById(long id) {
        return read(() -> svc.getParentById(id));
    }

    @Override public long[] getChildrenById(long id) {
        return read(() -> svc.getChildrenById(id));
    }

    @Override public long getFirstChildById(long id) {
        return read(() -> svc.getFirstChildById(id));
    }

    @Override public long getLastChildById(long id) {
        return read(() -> svc.getLastChildById(id));
    }

    @Override public long getNextSiblingById(long id) {
        return read(() -> svc.getNextSiblingById(id));
    }

    @Override public long getPrevSiblingById(long id) {
        return read(() -> svc.getPrevSiblingById(id));
    }

    @Override public long getContainingFileById(long id) {
        return read(() -> svc.getContainingFileById(id));
    }

    @Override public long resolveById(long id) {
        return read(() -> svc.resolveById(id));
    }

    @Override public long[] getReferencesById(long id) {
        return read(() -> svc.getReferencesById(id));
    }
}
