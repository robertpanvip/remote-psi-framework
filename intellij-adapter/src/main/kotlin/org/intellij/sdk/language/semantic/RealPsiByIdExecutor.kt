// 研究分支 research/pk-builder-native-ast：真实 PSI 树 executor（Kotlin）。
//
// 跨进程探针 ByIdServerProbe 用的是「假表」（硬编码 resolve(4)=6）；
// 本类把 ByIdCommandServer.ByIdExecutor 换成一棵真实原生 PSI 树：
//   - Kotlin 用 PsiBuilder 消费 Go 事件建树（GoDrivenFixture，docs/15）；
//   - PsiHandleRegistry 对真实树做 AST 前序遍历，前序序号即内部紧凑 id；
//   - PsiByIdService 把 getXxxById 全部 id 化（零语言代码，引用来源可注入）；
//   - 每个方法在 IDEA 读锁内执行——真实 PSI 访问必须在读线程，假表无此约束。
//
// 2026-12-09 由 Java 改写为 Kotlin。用户确认：树由 Kotlin 维护，
// resolveById/getReferencesById 走 Kotlin 的 PsiReference 是正确归属。
//
// 2026-12-08 id 统一（docs/17 §9-1）：byId 协议的对外 id 统一为 Snapshot
// NodeRecord.NodeID（Go emitter 输出的 FNV-1a 稳定 id）。nodeId 是稀疏 64 位
// 哈希，不能做数组下标——内部 PsiHandleRegistry 仍用前序 index 保 O(1) 邻接缓存，
// 本类在协议边界做 nodeId <-> index 的 O(1) 转换：
//   - 生产路径传 reader：externalIds[i] = reader.nodeAt(i).nodeId()（前序同构）；
//   - 无 Snapshot 的测试路径：externalIds[i] = i（恒等），旧测试零改动。
package org.intellij.sdk.language.semantic

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import dev.remotepsi.psi.ByIdCommandServer
import dev.remotepsi.reader.SnapshotReader

/** 接真实原生 PSI 树的 ByIdExecutor，取代跨进程探针里的假表。 */
class RealPsiByIdExecutor @JvmOverloads constructor(
    file: PsiFile,
    rp: PsiByIdService.ReferenceProvider = PsiByIdService.ReferenceProvider { e -> e.references },
    reader: SnapshotReader? = null
) : ByIdCommandServer.ByIdExecutor {

    private val reg = PsiHandleRegistry()
    private val svc = PsiByIdService(reg, rp)

    /** 内部前序 index -> 对外 id（生产=Snapshot nodeId；无 Snapshot=index 恒等）。 */
    private val externalIds: LongArray
    /** 对外 id -> 内部前序 index，HashMap O(1) 反查。 */
    private val indexByExternal: HashMap<Long, Int>

    /** 最近一次 byId 调用是否确实发生在 IDEA 读锁内（供测试断言）。 */
    @Volatile
    private var readLockObserved: Boolean = false

    /** 批量读锁外提：当前线程批量嵌套深度 >0 时 read() 跳过内层 runReadAction。 */
    private val batchDepth = ThreadLocal.withInitial { 0 }

    init {
        // id 绑定：建树后对真实 PSI 树做 AST 前序遍历，前序序号即内部紧凑 id。
        ApplicationManager.getApplication().runReadAction(
            ThrowableComputable<Unit, RuntimeException> { reg.indexTree(file); Unit }
        )
        val n = reg.size()
        // 前序同构前提：Snapshot 节点表前序 index i 与 PSI AST 前序 i 一一对应。
        // 若节点数不符（PsiBuilder 插入/合并节点）则安全降级为 index 恒等，绝不错位绑定 nodeId。
        val snap = reader
        val useNodeId = snap != null && n > 0 && snap.nodeTableCount == n.toLong()
        externalIds = LongArray(n) { i ->
            if (snap != null && useNodeId) snap.nodeAt(i.toLong()).nodeId() else i.toLong()
        }
        indexByExternal = HashMap(n * 2 + 1)
        for (i in 0 until n) indexByExternal[externalIds[i]] = i
    }

    // 显式函数而非 Kotlin 属性：Java 侧看到的方法名与 PSI 原 API 一致（registry()/boundRootId()），
    // 保证 Java 测试/调用方零改动。
    fun registry(): PsiHandleRegistry = reg
    fun service(): PsiByIdService = svc
    /** 最近一次 byId 调用是否发生在 IDEA 读锁内。 */
    fun isReadLockObserved(): Boolean = readLockObserved
    /** 根节点对外 id（生产=Snapshot root nodeId；测试=0）。 */
    fun boundRootId(): Long = externalRootId()
    /** 是否启用了 Snapshot nodeId 作为对外 id（供测试断言 id 统一生效）。 */
    fun usesNodeId(): Boolean = externalIds.isNotEmpty() && externalIds[0] != 0L

    /** 对外 id（nodeId）-> 内部前序 index。O(1)。 */
    private fun toIndex(externalId: Long): Long =
        indexByExternal[externalId]?.toLong() ?: PsiHandleRegistry.NULL_ID

    /** 内部前序 index -> 对外 id（nodeId）。O(1)。 */
    private fun toExternal(index: Long): Long =
        if (index < 0 || index >= externalIds.size) PsiHandleRegistry.NULL_ID
        else externalIds[index.toInt()]

    private fun externalRootId(): Long = toExternal(0L)

    /**
     * 批量读锁外提：一次 runReadAction 包住整批子命令，batchDepth 标记让内部
     * read() 跳过各自的内层锁——N 条子命令从 N 次读锁降到 1 次，并消除
     * isReferenceTo→resolve 的嵌套读锁。线程局部，安全。
     */
    override fun runBatch(body: () -> ByteArray): ByteArray =
        ApplicationManager.getApplication().runReadAction(
            ThrowableComputable<ByteArray, RuntimeException> {
                batchDepth.set(batchDepth.get() + 1)
                readLockObserved = true
                try {
                    body()
                } finally {
                    batchDepth.set(batchDepth.get() - 1)
                }
            }
        )

    /** 所有 byId 方法统一在 IDEA 读锁内执行——真实 PSI 的线程约束。
     *  批量上下文内读锁已由 runBatch 获取，直接执行以避免嵌套开销。 */
    private fun <T> read(body: () -> T): T {
        if (batchDepth.get() > 0) {
            readLockObserved = ApplicationManager.getApplication().isReadAccessAllowed
            return body()
        }
        return ApplicationManager.getApplication().runReadAction(
            ThrowableComputable<T, RuntimeException> {
                readLockObserved = ApplicationManager.getApplication().isReadAccessAllowed
                body()
            }
        )
    }

    // ---- 导航：对外收发 nodeId，内部走 PsiByIdService 的 O(1) 前序缓存 ----
    override fun getParentById(id: Long): Long = read { toExternal(svc.getParentById(toIndex(id))) }
    override fun getChildrenById(id: Long): LongArray = read { toExternalArray(svc.getChildrenById(toIndex(id))) }
    override fun getFirstChildById(id: Long): Long = read { toExternal(svc.getFirstChildById(toIndex(id))) }
    override fun getLastChildById(id: Long): Long = read { toExternal(svc.getLastChildById(toIndex(id))) }
    override fun getNextSiblingById(id: Long): Long = read { toExternal(svc.getNextSiblingById(toIndex(id))) }
    override fun getPrevSiblingById(id: Long): Long = read { toExternal(svc.getPrevSiblingById(toIndex(id))) }
    override fun getContainingFileById(id: Long): Long = read { toExternal(svc.getContainingFileById(toIndex(id))) }

    /** findChildrenOfTypeById(id, typeId)：硬切后 elementType 名为 "TYPE_<id>"，按数字 typeId 过滤。 */
    override fun findChildrenOfTypeIdById(id: Long, typeId: Long): LongArray = read {
        val e = reg[toIndex(id)] ?: return@read LongArray(0)
        val target = "TYPE_$typeId"
        val out = ArrayList<Long>()
        fun visit(el: PsiElement) {
            var c = el.firstChild
            while (c != null) {
                if (c.node?.elementType?.toString() == target) {
                    out.add(toExternal(reg.idOf(c)))
                }
                visit(c)
                c = c.nextSibling
            }
        }
        visit(e)
        LongArray(out.size) { out[it] }
    }

    // ---- 语义：仍在 Kotlin（树由 Kotlin 维护），对外收发 nodeId ----
    override fun resolveById(id: Long): Long = read { toExternal(svc.resolveById(toIndex(id))) }
    override fun getReferencesById(id: Long): LongArray = read { toExternalArray(svc.getReferencesById(toIndex(id))) }

    /** nodeId 空间守卫：任一为 NULL 或 resolve 落空都 false，避免 -1==-1 误判。 */
    override fun isReferenceToById(id: Long, targetId: Long): Boolean = read {
        if (id == ByIdCommandServer.NULL_ID || targetId == ByIdCommandServer.NULL_ID) return@read false
        val resolved = resolveById(id)
        resolved != ByIdCommandServer.NULL_ID && resolved == targetId
    }

    // ---- 标量：纯整数，可进环；字符串类（getText/getName）Go 本地 Snapshot 读，不进环 ----
    override fun getTextRangeById(id: Long): IntArray = read { svc.getTextRangeById(toIndex(id)) }
    override fun getElementTypeIdById(id: Long): Long = read {
        // 复用统一 typeId 解析：TYPE_<id> 取数字；文件根 IFileElementType -> TYPE_FILE(1)。
        dev.remotepsi.psi.RemotePsiContext.typeIdOf(reg[toIndex(id)]).toLong()
    }

    /** 把内部 index[] 映射为对外 nodeId[]。 */
    private fun toExternalArray(indices: LongArray): LongArray =
        LongArray(indices.size) { toExternal(indices[it]) }
}
