// 原生换代会话注册表（评审阶段 3）。
//
// documentId → NativePsiSession 的唯一宿主：Factory 打开原生树时登记并 adoptInitial，
// 文档编辑经 session.edit hook → 异步重解析 → 换代。
// 与 ByidTreeService 分工：后者只管「当前 PSI 树的 byId 操作」，本表管「跨代生命周期」
// （换代会话、版本状态机、旧代保活）。
//
// 运行时装配：生产路径通过 [configureRuntime] 注入 RemoteRuntime + snapshotDir，
// 新会话自动接 NativeRuntimeParseBridge；未装配时为只读模式（编辑进 DIRTY，不发请求）。
// Go 换 Rust 只需换注入的 RemoteRuntime，本表与会话零改动。
package dev.remotepsi.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import dev.remotepsi.reader.SnapshotReader
import dev.remotepsi.runtime.RemoteRuntime
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class NativePsiSessions {
    private data class RuntimeCfg(val runtime: RemoteRuntime, val dir: Path)

    private val sessions = ConcurrentHashMap<Long, NativePsiSession>()
    @Volatile private var runtimeCfg: RuntimeCfg? = null

    /** 装配后端运行时（幂等；新会话接桥，已存在会话补接桥）。 */
    @Synchronized
    fun configureRuntime(runtime: RemoteRuntime, snapshotDir: Path) {
        runtimeCfg = RuntimeCfg(runtime, snapshotDir)
        sessions.values.forEach { attachBridgeIfAbsent(it) }
    }

    fun hasRuntime(): Boolean = runtimeCfg != null

    private fun attachBridgeIfAbsent(session: NativePsiSession) {
        val cfg = runtimeCfg ?: return
        // 已有 parseExecutor 时保留（测试注入的 Mock 优先）；仅装配桥一次。
        if (session.hasParseExecutor()) return
        val bridge = NativeRuntimeParseBridge(
            cfg.runtime, session, session.project(), cfg.dir, null)
        session.attachParseExecutor(bridge)
    }

    /**
     * 登记会话并采纳 Factory 已建好的原生 PsiFile。已存在则复用（幂等，重复打开不换代）。
     * @return 该文档的换代会话
     */
    @Synchronized
    fun register(
        documentId: Long, project: Project, vf: VirtualFile,
        file: PsiFile, reader: SnapshotReader, rpc: SemanticRpcClient,
        treeService: ByidTreeService = ByidTreeService.getInstance()
    ): NativePsiSession {
        sessions[documentId]?.let { return it }
        val session = NativePsiSession(documentId, project, vf, treeService, null, rpc)
        session.adoptInitial(file, reader)
        attachBridgeIfAbsent(session)
        session.installEditHook()
        sessions[documentId] = session
        return session
    }

    fun session(documentId: Long): NativePsiSession? = sessions[documentId]

    /** 文档关闭：卸载 hook、清理会话。 */
    @Synchronized
    fun unregister(documentId: Long): NativePsiSession? {
        val s = sessions.remove(documentId) ?: return null
        s.uninstallEditHook()
        return s
    }

    fun size(): Int = sessions.size

    /** 测试用：清空全部（含 hook）。 */
    @Synchronized
    fun clear() {
        sessions.values.forEach { it.uninstallEditHook() }
        sessions.clear()
    }

    companion object {
        private val FALLBACK = NativePsiSessions()
        @JvmStatic
        fun getInstance(): NativePsiSessions = try {
            ApplicationManager.getApplication().getService(NativePsiSessions::class.java) ?: FALLBACK
        } catch (t: Throwable) {
            FALLBACK
        }
    }
}
