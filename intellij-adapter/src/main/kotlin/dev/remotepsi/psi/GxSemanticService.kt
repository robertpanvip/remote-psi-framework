// GX 语义后端装配（IDEA applicationService，阶段 4）。
//
// 生产 IDE 侧此前只把 .rpsi 快照读成原生 PSI 树，语义 rpc 恒为 NOOP——
// GX 的定义/引用/重命名/补全/跨包能力（gxserver + gox-core 统一核心）
// 从未接到原生 PSI 路径。本服务补上这条装配：
//   - 按系统属性懒启【单个】gxserver 子进程 + TcpSemanticRpcClient；
//   - 每个 documentId 一个 client，共享同一 channel（call synchronized 串行）；
//     单进程是关键——gxcore.Workspace 的跨文件/跨包语义要看到所有已打开文档。
//   - 文件绑定时按 Snapshot.languageId==6 注入 GX rpc 并后台预取（零 EDT 阻塞）。
//
// 系统属性（未配置 gxserver 时本服务 disabled，零副作用，回退 NOOP）：
//   -Drpsi.gx.server=<gxserver binary>  必需，Go GX 语义桥接二进制
//   -Drpsi.gx.out=<snapshot out dir>    必需，gxserver 快照输出目录
//
// 线程契约：所有跨进程 I/O 在 executeOnPooledThread 后台执行；IDE 扩展点只读本地缓存。
package dev.remotepsi.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import dev.remotepsi.semantic.TcpRpcChannel
import dev.remotepsi.semantic.TcpSemanticRpcClient
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.APP)
class GxSemanticService {
    private data class OpenKey(val uri: String, val version: Long)

    // 单个共享 gxserver 进程 + channel。跨文件/跨包语义依赖它看到所有文档。
    private var channel: TcpRpcChannel? = null
    private val clients = ConcurrentHashMap<Long, TcpSemanticRpcClient>()
    private val failedDocs = ConcurrentHashMap.newKeySet<Long>()
    // 已 open+预取的 (documentId -> uri/version)：重复 findFile 不重复 didOpen/预取。
    private val opened = ConcurrentHashMap<Long, OpenKey>()

    val outDir: String? = System.getProperty(OUT_PROP)
    val serverBin: String? = System.getProperty(SERVER_PROP)

    /** 是否启用真实 GX 语义后端：配置了可执行 gxserver + out 目录。 */
    val enabled: Boolean get() =
        outDir != null && serverBin != null && Files.isExecutable(Paths.get(serverBin))

    /**
     * 返回指定 document 的 GX 语义客户端；未启用/启动失败返回 null（回退 NOOP）。
     * 懒启动共享 gxserver，每 document 一个 client（共享 channel），幂等、线程安全。
     */
    fun rpc(documentId: Long): SemanticRpcClient? {
        if (!enabled || failedDocs.contains(documentId)) return null
        clients[documentId]?.let { return it }
        return synchronized(this) {
            clients[documentId]?.let { return it }
            try {
                val ch = channel ?: TcpRpcChannel(serverBin!!, "-out", outDir!!).also { channel = it }
                val c = TcpSemanticRpcClient(ch, documentId)
                clients[documentId] = c
                c
            } catch (t: Throwable) {
                failedDocs.add(documentId)
                System.err.println("GxSemanticService rpc failed for doc $documentId: $t")
                null
            }
        }
    }

    /**
     * 打开/切换 GX 文档并后台预取语义缓存。立即返回，不阻塞 EDT。
     * importPath 可选：提供后 gxserver 用它区分同名包（a/util 与 b/util）。
     */
    fun ensureOpenAndPrefetch(documentId: Long, uri: String, source: String,
                              snapshotId: Long, version: Long, importPath: String = "") {
        val c = rpc(documentId) as? TcpSemanticRpcClient ?: return
        val key = OpenKey(uri, version)
        if (key == opened[documentId]) return // 同代已 open+预取
        opened[documentId] = key
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                c.openGx(uri, source, snapshotId, version, importPath)
                c.prefetchSemanticTokens(uri).get()
                c.semanticTokens(snapshotId, version, uri)
                    .map { it.startUtf16 }.distinct().forEach { off ->
                        c.prefetchHover(uri, off).get()
                        // 同时预取跨文件定义：std/GOROOT 符号（如 fmt.Sprintf）的跳转目标。
                        // 与 hover 同一批 offset，落空（非符号位置/gxserver 未启用）时静默跳过。
                        c.prefetchDefinition(uri, off).get()
                    }
            } catch (t: Throwable) {
                // 后台失败不污染 IDE：缓存为空时扩展点自动降级到静态壳。
                System.err.println("GxSemanticService prefetch failed: $t")
            }
        }
    }

    fun close() {
        for (c in clients.values) {
            try { c.close() } catch (ignored: Throwable) { }
        }
        clients.clear()
        try { channel?.close() } catch (ignored: Throwable) { }
        channel = null
        failedDocs.clear()
        opened.clear()
    }

    companion object {
        const val SERVER_PROP = "rpsi.gx.server"
        const val OUT_PROP = "rpsi.gx.out"

        @JvmStatic
        fun getInstance(): GxSemanticService = try {
            ApplicationManager.getApplication().getService(GxSemanticService::class.java)
                ?: GxSemanticService()
        } catch (t: Throwable) {
            GxSemanticService()
        }
    }
}
