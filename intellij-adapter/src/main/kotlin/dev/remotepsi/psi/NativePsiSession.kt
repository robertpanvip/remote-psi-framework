// 原生 AST 换代会话（评审阶段 3：真实增量编辑）。
//
// 背景：Document/PSI/Snapshot 版本一致性状态机原先只在影子 PSI 路径存在
// （RemotePsiSession → RemotePsiFactory/RemotePsiFile）。原生 AST 路径（Go 解析 →
// PsiBuilder → 原生 PsiFile → ByidTreeService）缺少等价的换代会话，导致编辑后
// 无法把「新 Snapshot → 新原生 AST → 原子换代」串起来。
//
// 本类严格复用评审锁定的身份模型，不共享可变树：
//   - Snapshot NodeID/Reader 归 Go：语义查询、跨进程、稳定身份；
//   - PsiFile/ASTNode 对象身份归 JVM：PSI 导航、编辑器、平台缓存。
// 编辑后：Go 执行增量解析 → 发布新 Snapshot → 本会话构建新原生 AST →
// 原子替换 ByidTreeService 当前入口 → 旧 PsiFile 继续绑定旧 Snapshot 至生命周期结束。
// IntelliJ 的 AST diff 复用是后续优化，不在本会话内——不为增量复用破坏两边身份模型。
//
// 状态机（每 documentId 一份，与 RemotePsiSession 同语义）：
//   CURRENT ──edit(dv++)──▶ DIRTY/PARSING ──requestParse(dv)──▶ onSnapshotReady(dv,...)
//      ▲                                                            │ 版本闸门：只接受 == 当前 dv
//      └────────────── psiGeneration++ ── SWITCHING ◀──────────────┘
// 过期（乱序/迟到）结果一律丢弃；psiGeneration 单调递增，供调用方检测换代。
//
// 线程模型：状态/指针变更受短临界区 lock 保护（无 I/O）；buildFromSnapshot 必须在 EDT
// 写锁内执行（PsiBuilder 建树 + Document 一致）。异步桥（NativeRuntimeParseBridge）
// 负责把后台解析回调切回 EDT 后再调用 onSnapshotReady；确定性测试可直接在 EDT 同步调用。
package dev.remotepsi.psi

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import dev.remotepsi.nativeast.NativeAstBuilder
import dev.remotepsi.nativeast.NativeBuildResult
import dev.remotepsi.nativeast.NativeTreeIndexer
import dev.remotepsi.reader.SnapshotReader
import dev.remotepsi.runtime.RuntimeSupport
import dev.remotepsi.runtime.SnapshotSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

class NativePsiSession @JvmOverloads constructor(
    val documentId: Long,
    private val project: Project,
    private val virtualFile: VirtualFile?,
    private val treeService: ByidTreeService,
    parseExecutor: ParseExecutor? = null,
    private val rpc: SemanticRpcClient = SemanticRpcClient.NOOP,
    private val fileName: String = "native.rpsi"
) {
    /** 解析执行器可在文件打开后注入（生产文档服务器/测试 Mock）；只读模式为 null。 */
    @Volatile private var parseExecutor: ParseExecutor? = parseExecutor

    /** 注入/替换解析执行器（换代会话在装配运行时后调用）。 */
    fun attachParseExecutor(exec: ParseExecutor?) { parseExecutor = exec }

    /** 是否已装配解析执行器（注册表装配桥时避免重复覆盖测试注入的 Mock）。 */
    fun hasParseExecutor(): Boolean = parseExecutor != null

    /** 供注册表装配桥时取 Project。 */
    fun project(): Project = project
    enum class State { CURRENT, DIRTY, PARSING, SWITCHING }

    /** 异步解析执行器（SPI 桥实现）：携带发起时的 documentVersion，结果必须回带。 */
    fun interface ParseExecutor {
        fun requestParse(documentId: Long, documentVersion: Long, text: String)
    }

    /** 换代完成监听（EDT，CURRENT 后回调）。 */
    fun interface GenerationListener {
        fun onSwitched(documentId: Long, documentVersion: Long, snapshotId: Long, psiGeneration: Long)
    }

    private data class PendingParse(val documentVersion: Long)
    /** 一代原生树：PsiFile（JVM 身份）+ 其绑定 Snapshot（Go 身份），二者不可变绑定。 */
    private data class Generation(val file: PsiFile, val reader: SnapshotReader, val snapshotId: Long)

    private val lock = ReentrantLock()
    @Volatile private var state: State = State.CURRENT
    private val documentVersion = AtomicLong(-1) // -1 = 未绑定 Snapshot
    private val psiGeneration = AtomicLong(0)
    @Volatile private var pending: PendingParse? = null
    @Volatile private var currentFile: PsiFile? = null
    @Volatile private var currentReader: SnapshotReader? = null
    @Volatile private var currentSnapshotId = -1L

    /** 含当前代的全部代（旧代保活；旧 PsiFile 继续读旧 Snapshot，不被重指向）。 */
    private val generations = CopyOnWriteArrayList<Generation>()
    private val listeners = CopyOnWriteArrayList<GenerationListener>()
    private val staleParseDiscarded = AtomicLong(0)
    private val discardedByDv = ConcurrentHashMap<Long, String>()

    private val builder = NativeAstBuilder.getInstance()

    // ---- 只读观测（Java 侧显式函数，非属性，避免 getter 名歧义） ----
    fun sessionDocumentId(): Long = documentId
    fun state(): State = state
    fun documentVersion(): Long = documentVersion.get()
    fun psiGeneration(): Long = psiGeneration.get()
    fun currentSnapshotId(): Long = currentSnapshotId
    fun currentFile(): PsiFile? = currentFile
    fun currentReader(): SnapshotReader? = currentReader
    fun staleParseDiscardedCount(): Long = staleParseDiscarded.get()
    fun discardedParses(): Map<Long, String> = HashMap(discardedByDv)
    fun generationCount(): Int = generations.size

    // ---- 初始绑定 ----

    /**
     * 初始绑定：从 Snapshot 构建原生 AST + 挂载上下文/索引 + 绑定 byId 服务。
     * 供无 Factory 的装配路径（测试/独立宿主）使用；必须在 EDT 写锁内调用。
     */
    fun bindInitial(reader: SnapshotReader): PsiFile {
        lock.lock()
        try {
            check(state == State.CURRENT && currentFile == null) {
                "bindInitial requires a fresh CURRENT session, state=$state"
            }
        } finally {
            lock.unlock()
        }
        return registerAccepted(reader)
    }

    /**
     * 采纳 Factory 已建好的原生 PsiFile（避免文件打开时二次建树）。
     * Factory 已在真实 VirtualFile 上完成 buildFromSnapshot + attach，这里只接管指针。
     */
    fun adoptInitial(file: PsiFile, reader: SnapshotReader) {
        lock.lock()
        try {
            check(state == State.CURRENT && currentFile == null) {
                "adoptInitial requires a fresh CURRENT session, state=$state"
            }
            currentFile = file
            currentReader = reader
            currentSnapshotId = reader.snapshotId
            documentVersion.set(reader.documentVersion)
            generations.add(Generation(file, reader, reader.snapshotId))
        } finally {
            lock.unlock()
        }
    }

    /** 构建原生 AST 并挂载语义上下文 + nodeId 索引，返回 PsiFile。 */
    private fun buildAndAttach(reader: SnapshotReader): PsiFile {
        val built: NativeBuildResult = builder.buildFromSnapshot(
            project, documentId, reader, treeService, fileName, virtualFile, rpc)
        return attachBuilt(built, reader)
    }

    private fun attachBuilt(built: NativeBuildResult, reader: SnapshotReader): PsiFile {
        val file = built.psiFile
        RemotePsiContext.attach(file, RemotePsiContext(reader, rpc, documentId))
        NativeTreeIndexer.attach(file, reader)
        return file
    }

    private fun registerAccepted(reader: SnapshotReader): PsiFile {
        val file = buildAndAttach(reader)
        lock.lock()
        try {
            currentFile = file
            currentReader = reader
            currentSnapshotId = reader.snapshotId
            documentVersion.set(reader.documentVersion)
            generations.add(Generation(file, reader, reader.snapshotId))
        } finally {
            lock.unlock()
        }
        return file
    }

    // ---- 编辑路径（DocumentListener / edit hook，EDT，零阻塞） ----

    /**
     * 安装 edit hook 到 RemoteDocumentSync：Document 每次编辑回调本会话的 onDocumentEdited。
     * 与 RemoteDocumentSync 的版本自增同伐——本会话 documentVersion 也恰好 +1。
     */
    fun installEditHook() {
        RemoteDocumentSync.setEditHook(documentId) { _: Long, text: String -> onDocumentEdited(text) }
    }

    /** 卸载 edit hook。 */
    fun uninstallEditHook() = RemoteDocumentSync.setEditHook(documentId, null)

    /**
     * Document 已修改：dv++，进入 PARSING 并异步发起全量重解析。
     * 合并策略：已在 PARSING 仍发新请求（携带更高 dv），旧结果由版本闸门丢弃。
     * @return 发起解析的 documentVersion；无 executor（只读模式）返回 -1
     */
    fun onDocumentEdited(newText: String): Long {
        val exec = parseExecutor
        lock.lock()
        try {
            val dv = documentVersion.incrementAndGet()
            if (exec == null) {
                state = State.DIRTY
                return -1
            }
            state = State.PARSING
            pending = PendingParse(dv)
            exec.requestParse(documentId, dv, newText)
            return dv
        } finally {
            lock.unlock()
        }
    }

    /** 当前在途解析的 documentVersion；无在途返回 -1。 */
    fun latestParseVersion(): Long = pending?.documentVersion ?: -1L

    // ---- 解析结果路径（后台回调经桥切回 EDT 后调用） ----

    /** 文件 transport 便捷重载。 */
    fun onSnapshotReady(resultDocumentVersion: Long, snapshotId: Long, snapshotPath: java.nio.file.Path): Boolean =
        onSnapshotReady(resultDocumentVersion, snapshotId, RuntimeSupport.FileSnapshotSource(snapshotPath))

    /**
     * Go 返回新 Snapshot。只有携带【当前】documentVersion 的结果允许发布：
     * 过期（dv < 当前，或无在途请求）结果一律丢弃，绝不覆盖新版本。
     * @return true = 已接受并完成换代（CURRENT）；false = 过期丢弃
     */
    fun onSnapshotReady(resultDocumentVersion: Long, snapshotId: Long, source: SnapshotSource): Boolean {
        // 1) 版本闸门（短临界区，无 I/O）
        lock.lock()
        try {
            val p = pending
            val cur = documentVersion.get()
            val stale = p == null || resultDocumentVersion != cur || resultDocumentVersion < cur
            if (stale) {
                staleParseDiscarded.incrementAndGet()
                discardedByDv[resultDocumentVersion] = source.describe()
                if (p == null && state == State.PARSING) state = State.DIRTY
                return false
            }
            state = State.SWITCHING
        } finally {
            lock.unlock()
        }

        // 2) 打开 Reader + 身份三重校验（锁外 I/O；shm slot epoch 校验在 open() 内）
        val reader = source.open()
        if (reader.documentId != documentId || reader.documentVersion != resultDocumentVersion
            || reader.snapshotId != snapshotId) {
            try { reader.close() } catch (_: Exception) {}
            lock.lock()
            try { state = State.DIRTY } finally { lock.unlock() }
            throw java.io.IOException(
                "snapshot identity mismatch: doc=${reader.documentId} dv=${reader.documentVersion} " +
                    "snap=${reader.snapshotId} (expected $documentId/$resultDocumentVersion/$snapshotId)")
        }

        // 3) 换代前二次校验：SWITCHING 期间若又来编辑（pending 版本已变），
        //    在【任何 rebind 之前】丢弃本次结果——杜绝把 byId 当前入口绑到过期树。
        //    （EDT 写锁内整个方法对编辑原子，此处是跨线程调用的防御性双检。）
        lock.lock()
        try {
            val p = pending
            if (p == null || p.documentVersion != resultDocumentVersion) {
                staleParseDiscarded.incrementAndGet()
                discardedByDv[resultDocumentVersion] = source.describe()
                state = State.DIRTY
                try { reader.close() } catch (_: Exception) {}
                return false
            }
        } finally {
            lock.unlock()
        }

        // 4) 构建新原生 AST + 换代（EDT 写锁内）。buildFromSnapshot 内部 rebind byId 当前入口；
        //    旧 PsiFile 仍持有旧 provider/旧 Snapshot，按 (docId, snapshotId) 隔离，不串代。
        val newFile = buildAndAttach(reader)

        lock.lock()
        try {
            currentFile = newFile
            currentReader = reader
            currentSnapshotId = snapshotId
            generations.add(Generation(newFile, reader, snapshotId))
            pending = null
            psiGeneration.incrementAndGet()
            state = State.CURRENT
        } finally {
            lock.unlock()
        }
        notifySwitched(resultDocumentVersion, snapshotId)
        return true
    }

    private fun notifySwitched(dv: Long, snapshotId: Long) {
        for (l in listeners) l.onSwitched(documentId, dv, snapshotId, psiGeneration.get())
    }

    fun addGenerationListener(l: GenerationListener) { listeners.add(l) }

    // ---- 查询路径 ----

    /** 当前代 PsiFile。 */
    fun file(): PsiFile? = currentFile

    /** 语义结果是否过期（供 Semantic RPC 返回校验）：snapshotId 不符或 dv 落后即过期。 */
    fun isSemanticStale(snapshotId: Long, dv: Long): Boolean {
        val f = currentFile ?: return true
        if (RemotePsiContext.of(f)?.snapshotId != snapshotId) return true
        return dv < documentVersion.get()
    }

    /** 旧代（含当前）的 PsiFile 列表，按换代顺序。 */
    fun generationFiles(): List<PsiFile> = generations.map { it.file }

    /** 从 userData 取某 PsiFile 绑定的 snapshotId（供测试断言不可变绑定）。 */
    fun snapshotIdOf(file: PsiFile): Long = RemotePsiContext.of(file)?.snapshotId ?: -1L
}
