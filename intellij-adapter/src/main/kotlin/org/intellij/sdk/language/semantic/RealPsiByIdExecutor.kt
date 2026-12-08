// 研究分支 research/pk-builder-native-ast：真实 PSI 树 executor（Kotlin）。
//
// 跨进程探针 ByIdServerProbe 用的是「假表」（硬编码 resolve(4)=6）；
// 本类把 ByIdCommandServer.ByIdExecutor 换成一棵真实原生 PSI 树：
//   - Kotlin 用 PsiBuilder 消费 Go 事件建树（GoDrivenFixture，docs/15）；
//   - PsiHandleRegistry 对真实树做 AST 前序遍历，前序序号即稳定 id（id 绑定）；
//   - PsiByIdService 把 getXxxById 全部 id 化（零语言代码，引用来源可注入）；
//   - 每个方法在 IDEA 读锁内执行——真实 PSI 访问必须在读线程，假表无此约束。
//
// 2026-12-09 由 Java 改写为 Kotlin。用户确认：树由 Kotlin 维护，
// resolveById/getReferencesById 走 Kotlin 的 PsiReference 是正确归属。
package org.intellij.sdk.language.semantic

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.psi.PsiFile
import dev.remotepsi.psi.ByIdCommandServer

/** 接真实原生 PSI 树的 ByIdExecutor，取代跨进程探针里的假表。 */
class RealPsiByIdExecutor @JvmOverloads constructor(
    file: PsiFile,
    rp: PsiByIdService.ReferenceProvider = PsiByIdService.ReferenceProvider { e -> e.references }
) : ByIdCommandServer.ByIdExecutor {

    private val reg = PsiHandleRegistry()
    private val svc = PsiByIdService(reg, rp)

    /** 最近一次 byId 调用是否确实发生在 IDEA 读锁内（供测试断言）。 */
    @Volatile
    private var readLockObserved: Boolean = false

    init {
        // id 绑定：建树后对真实 PSI 树做 AST 前序遍历，前序序号即跨语言稳定 id。
        ApplicationManager.getApplication().runReadAction(
            ThrowableComputable<Unit, RuntimeException> { reg.indexTree(file); Unit }
        )
    }

    // 显式函数而非 Kotlin 属性：Java 侧看到的方法名与 PSI 原 API 一致（registry()/boundRootId()），
    // 保证 Java 测试/调用方零改动。
    fun registry(): PsiHandleRegistry = reg
    fun service(): PsiByIdService = svc
    /** 最近一次 byId 调用是否发生在 IDEA 读锁内。 */
    fun isReadLockObserved(): Boolean = readLockObserved
    /** 根节点 id（绑定后固定为 0）。 */
    fun boundRootId(): Long = 0L

    /** 所有 byId 方法统一在 IDEA 读锁内执行——真实 PSI 的线程约束。 */
    private fun <T> read(body: () -> T): T {
        return ApplicationManager.getApplication().runReadAction(
            ThrowableComputable<T, RuntimeException> {
                readLockObserved = ApplicationManager.getApplication().isReadAccessAllowed
                body()
            }
        )
    }

    override fun getParentById(id: Long): Long = read { svc.getParentById(id) }
    override fun getChildrenById(id: Long): LongArray = read { svc.getChildrenById(id) }
    override fun getFirstChildById(id: Long): Long = read { svc.getFirstChildById(id) }
    override fun getLastChildById(id: Long): Long = read { svc.getLastChildById(id) }
    override fun getNextSiblingById(id: Long): Long = read { svc.getNextSiblingById(id) }
    override fun getPrevSiblingById(id: Long): Long = read { svc.getPrevSiblingById(id) }
    override fun getContainingFileById(id: Long): Long = read { svc.getContainingFileById(id) }
    override fun resolveById(id: Long): Long = read { svc.resolveById(id) }
    override fun getReferencesById(id: Long): LongArray = read { svc.getReferencesById(id) }
}
