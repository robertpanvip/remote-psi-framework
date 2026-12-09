// tsgo 语义后端装配（IDEA applicationService）。
//
// 生产 IDE 侧此前只从磁盘快照读结构，rpc 恒为 NOOP——语义能力（hover/诊断/补全/
// 高亮）只在独立验证程序里跑通。本服务补上生产装配：按系统属性懒启 tsgoserver
// 子进程 + TcpSemanticRpcClient，文件绑定时注入真实 rpc，并在文档打开/换代后
// 后台预取 hover/tokens/diagnose（零 EDT 阻塞）。
//
// 系统属性（未配置 tsc 时本服务 disabled，零副作用，行为与改造前一致）：
//   -Drpsi.tsgo.tsc=<tsc/tsgo binary>   必需，LSP 后端可执行文件
//   -Drpsi.tsgo.out=<snapshot out dir>  必需，tsgoserver 快照输出目录
//   -Drpsi.tsgo.server=<tsgoserver bin> 必需，Go 桥接二进制
//   -Drpsi.tsgo.root=<workspace root uri>  可选，默认 file:///tmp/tsgo-e2e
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
class TsgoSemanticService {
    private data class Conn(val channel: TcpRpcChannel, val client: TcpSemanticRpcClient)
    private data class OpenKey(val uri: String, val version: Long)
    private val conns = ConcurrentHashMap<Long, Conn>()
    private val failedDocs = ConcurrentHashMap.newKeySet<Long>()
    // 已 open+预取的 (documentId -> uri/version)：重复 findFile 不重复 didOpen/预取。
    private val opened = ConcurrentHashMap<Long, OpenKey>()

    val tscPath: String? = System.getProperty(TSC_PROP)
    val outDir: String? = System.getProperty(OUT_PROP)
    val rootUri: String = System.getProperty(ROOT_PROP, "file:///tmp/tsgo-e2e")
    val serverBin: String? = System.getProperty(SERVER_PROP)

    /** 是否启用真实语义后端：配置了可执行 tsc/out/server。 */
    val enabled: Boolean get() =
        tscPath != null && outDir != null && serverBin != null &&
            Files.isExecutable(Paths.get(tscPath)) && Files.isExecutable(Paths.get(serverBin))

    /**
     * 返回指定 document 的真实语义客户端；未启用/启动失败返回 null（回退 NOOP）。
     * 每个 document 一个独立 tsgoserver 进程 + channel（避免单连接多 client 串扰）。
     * 懒启动、幂等、线程安全。
     */
    fun rpc(documentId: Long): SemanticRpcClient? {
        if (!enabled || failedDocs.contains(documentId)) return null
        conns[documentId]?.let { return it.client }
        return synchronized(this) {
            conns[documentId]?.let { return it.client }
            try {
                val ch = TcpRpcChannel(serverBin!!,
                    "-tsc", tscPath!!, "-out", outDir!!, "-root", rootUri)
                val c = TcpSemanticRpcClient(ch, documentId)
                conns[documentId] = Conn(ch, c)
                c
            } catch (t: Throwable) {
                failedDocs.add(documentId)
                null
            }
        }
    }

    /**
     * 打开/切换 tsgo 文档并后台预取语义缓存。立即返回，不阻塞 EDT。
     * 预取顺序：诊断 → 语义 token → 按 token 起点逐个 hover。
     */
    fun ensureOpenAndPrefetch(documentId: Long, uri: String, source: String,
                              snapshotId: Long, version: Long) {
        val c = rpc(documentId) as? TcpSemanticRpcClient ?: return
        val key = OpenKey(uri, version)
        if (key == opened[documentId]) return // 同代已 open+预取
        opened[documentId] = key
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                c.openTsgo(uri, source, snapshotId, version)
                c.prefetchDiagnostics(uri).get()
                c.prefetchSemanticTokens(uri).get()
                val tokens = c.semanticTokens(snapshotId, version, uri)
                for (off in tokens.map { it.startUtf16 }.distinct()) {
                    c.prefetchHover(uri, off).get()
                }
            } catch (t: Throwable) {
                // 后台失败不污染 IDE：缓存为空时扩展点自动降级到静态壳。
                System.err.println("TsgoSemanticService prefetch failed: $t")
            }
        }
    }

    fun close() {
        for (conn in conns.values) {
            try { conn.client.close() } catch (ignored: Throwable) { }
        }
        conns.clear()
        failedDocs.clear()
        opened.clear()
    }

    companion object {
        const val TSC_PROP = "rpsi.tsgo.tsc"
        const val OUT_PROP = "rpsi.tsgo.out"
        const val ROOT_PROP = "rpsi.tsgo.root"
        const val SERVER_PROP = "rpsi.tsgo.server"

        @JvmStatic
        fun getInstance(): TsgoSemanticService = try {
            ApplicationManager.getApplication().getService(TsgoSemanticService::class.java)
                ?: TsgoSemanticService()
        } catch (t: Throwable) {
            TsgoSemanticService()
        }
    }
}
