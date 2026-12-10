// byId 树服务（Kotlin / IDEA 运行时服务，applicationService）。
//
// 用户锁定架构：Go/Rust 提供全部语言服务（解析/高亮/重命名/跨文件跳转/引用），
// Kotlin 侧只提供「操作树的 byId API」——本服务就是这些 API 的运行时宿主：
//   - 按 documentId 维护一棵原生 PSI 树 ↔ RealPsiByIdExecutor 的绑定；
//   - PSI 换代时 rebind，遵守 PSI 不可变绑定语义（旧 PSI 仍指向旧 Snapshot）；
//   - Go 经反向 SPSC 环发纯整数帧，dispatch(documentId, frame) 路由到对应树的 executor。
//
// 生命周期：plugin.xml 注册为 applicationService，随 IDEA 应用启停托管。
// 换代编排在 Go 侧（Go 感知新 snapshot 后调 rebind），Kotlin 只做树操作——
// 这样 Go 换 Rust 时本服务与 byId 线协议零改动。
package dev.remotepsi.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.psi.PsiFile
import dev.remotepsi.reader.SnapshotReader
import org.intellij.sdk.language.semantic.RealPsiByIdExecutor
import java.util.concurrent.ConcurrentHashMap

/**
 * 运行时 byId 树服务：documentId → 真实 PSI 树的 byId executor。
 *
 * 通过 plugin.xml 注册为 applicationService，用 [getInstance] 获取。
 * executor 的每个方法在 IDEA 读锁内执行（见 RealPsiByIdExecutor.read）。
 */
class ByidTreeService {
    private data class Binding(val executor: RealPsiByIdExecutor, val dispatcher: ByIdCommandServer)

    private val bindings = ConcurrentHashMap<Long, Binding>()

    /**
     * 绑定一棵真实 PSI 树，返回根节点对外 id。
     * 传 reader 时 byId 协议的 id 统一为 Snapshot NodeID（生产路径）；
     * 不传时退化为 AST 前序 index（无 Snapshot 的测试/协议建树路径）。
     * 换代时旧绑定直接被替换。
     */
    @JvmOverloads
    @Synchronized
    fun bind(documentId: Long, file: PsiFile, reader: SnapshotReader? = null): Long {
        val exec = RealPsiByIdExecutor(file, reader = reader) // 默认引用来源：IDEA contributor，零语言代码
        bindings[documentId] = Binding(exec, ByIdCommandServer.forDispatch(exec))
        return exec.boundRootId()
    }

    /** PSI 换代：重新绑定新树（旧 PSI 对象仍指向旧 Snapshot，此处只换当前入口）。 */
    @JvmOverloads
    fun rebind(documentId: Long, file: PsiFile, reader: SnapshotReader? = null): Long =
        bind(documentId, file, reader)

    /**
     * 解绑（文档关闭/快照释放时）。
     * 联动清理按文档隔离的反查表与文档同步跟踪，避免长会话里陈旧 PsiElement 强引用泄漏
     * （评审 P1-2 换代泄漏 + 阶段 2 生命周期）。
     */
    @Synchronized
    fun unbind(documentId: Long) {
        bindings.remove(documentId)
        dev.remotepsi.nativeast.NativeTreeIndexer.clear(documentId)
        RemoteDocumentSync.forget(documentId)
    }

    /** 取某 document 的 executor。 */
    fun executor(documentId: Long): RealPsiByIdExecutor? = bindings[documentId]?.executor

    /** 当前绑定的 PsiFile。 */
    fun file(documentId: Long): PsiFile? = executor(documentId)?.registry()?.get(0L)?.containingFile

    /**
     * 路由一条纯整数命令帧到指定文档的树：请求 [op][u64...] → 响应 [status][u64 ids...]。
     * Go 跨进程命令经 ByIdCommandServer 环收到后，按 documentId 调这里。
     * 未绑定返回 status=1 空响应。
     */
    fun dispatch(documentId: Long, frame: ByteArray): ByteArray =
        bindings[documentId]?.dispatcher?.dispatch(frame)
            ?: ByIdCommandServer.encodeError()

    fun boundDocumentCount(): Int = bindings.size

    companion object {
        /** 容器未注册 applicationService 时的 fallback（测试/轻量环境）。 */
        private val FALLBACK = ByidTreeService()

        @JvmStatic
        fun getInstance(): ByidTreeService = try {
            ApplicationManager.getApplication().getService(ByidTreeService::class.java) ?: FALLBACK
        } catch (t: Throwable) {
            FALLBACK
        }
    }
}
