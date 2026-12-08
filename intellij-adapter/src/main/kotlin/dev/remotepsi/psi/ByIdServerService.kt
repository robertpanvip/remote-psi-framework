// byId 跨进程服务端宿主（Kotlin / IDEA applicationService）。
//
// docs/17 §9-4：此前跨进程验证（run_byid_cross.sh）用的是假表 ByIdServerProbe，
// 在独立 JVM 里跑；真实树验证只在 IDEA 进程内经 dispatch 完成。二者合并需要
// 在 IDEA 进程内真正打开反向 SPSC 环、用 RealPsiByIdExecutor 启动 ByIdCommandServer。
//
// 本服务就是这座桥的运行时宿主：
//   - 持有 documentId → ByIdCommandServer（每个 arena 对应一棵真实树）；
//   - start(documentId, arenaPath) 用 ByidTreeService 的真实树 executor 打开 arena
//     并启动后台轮询线程；Go 侧经该 arena 的反向环发纯整数命令；
//   - stop/stopAll 随 IDEA 应用关闭释放。
//
// 生产自动启动：系统属性 rpsi.byid.arena=<arena 路径> + rpsi.byid.document=<id>
// 由 postStartupActivity（ByIdServerStartup）读取并调用 start。未配置则不启动，
// 零副作用——装配方（Go/Rust 侧）负责创建 arena 与配置属性。
package dev.remotepsi.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

@Service(Service.Level.APP)
class ByIdServerService {
    private val servers = ConcurrentHashMap<Long, ByIdCommandServer>()

    /**
     * 用真实树 executor 打开 arena 并启动后台轮询。
     * @return true 启动成功；false 表示该 document 未绑定真实树或 arena 不可用。
     */
    @Synchronized
    fun start(documentId: Long, arenaPath: String): Boolean {
        if (servers.containsKey(documentId)) return true // 幂等
        val exec = ByidTreeService.getInstance().executor(documentId) ?: return false
        val server = try {
            ByIdCommandServer.open(Paths.get(arenaPath), exec)
        } catch (t: Throwable) {
            return false
        }
        server.start()
        servers[documentId] = server
        return true
    }

    /** 停止某 document 的 arena 服务。 */
    @Synchronized
    fun stop(documentId: Long) {
        servers.remove(documentId)?.close()
    }

    /** 停止全部（应用关闭时）。 */
    @Synchronized
    fun stopAll() {
        for (s in servers.values) s.close()
        servers.clear()
    }

    fun isRunning(documentId: Long): Boolean = servers.containsKey(documentId)
    fun runningCount(): Int = servers.size

    companion object {
        @JvmStatic
        fun getInstance(): ByIdServerService = try {
            ApplicationManager.getApplication().getService(ByIdServerService::class.java)
                ?: ByIdServerService()
        } catch (t: Throwable) {
            ByIdServerService()
        }

        const val ARENA_PROP = "rpsi.byid.arena"
        const val DOCUMENT_PROP = "rpsi.byid.document"
    }
}
