// IDEA 启动后按系统属性自动启动 byId arena 服务端（生产装配入口）。
//
// 属性：
//   -Drpsi.byid.arena=/dev/shm/rpsi-byid-<doc>   arena 路径（Go 侧先创建）
//   -Drpsi.byid.document=<docId>                  对应的 documentId（真实树须已 bind）
//
// 未配置属性则什么都不做——默认行为零副作用。真实树的绑定由 FileViewProvider
// 在打开 doc-<id>.rpsi 时 lazy 完成；本 activity 只负责打开反向环服务。
// 若绑定尚未完成（start 返回 false），装配方需在绑定后显式调用 ByIdServerService.start。
package dev.remotepsi.psi

import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupActivity

class ByIdServerStartup : StartupActivity {
    override fun runActivity(project: Project) {
        val arena = System.getProperty(ByIdServerService.ARENA_PROP) ?: return
        val doc = System.getProperty(ByIdServerService.DOCUMENT_PROP)?.toLongOrNull() ?: return
        ByIdServerService.getInstance().start(doc, arena)
    }
}
