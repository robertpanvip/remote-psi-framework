// 原生 AST 换代会话 ↔ RemoteRuntime SPI 的异步桥（评审阶段 3）。
//
// 职责（与影子路径 RuntimeParseBridge 对称，但结果必须回 EDT 建树）：
//   - requestParse 携带 documentVersion，经 SPI requestSnapshot 发起全量重解析；
//   - 结果在后台线程完成，marshal 到 EDT 写锁内调用 session.onSnapshotReady
//     （PsiBuilder 建树 + Document 一致必须在 EDT；绝不回后台建 PSI）；
//   - Runtime 失败：记录失败计数 + errorSink，会话保持 DIRTY 等待下次编辑重试，
//     不吞异常也不污染状态。
//
// 用法：
//   val bridge = NativeRuntimeParseBridge(rt, session, project, snapshotDir, errorSink)
//   session.installEditHook()   // hook 调 session.onDocumentEdited → parseExecutor=bridge
package dev.remotepsi.psi

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.project.Project
import dev.remotepsi.runtime.RemoteRuntime
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer

class NativeRuntimeParseBridge(
    private val runtime: RemoteRuntime,
    private val session: NativePsiSession,
    private val project: Project,
    private val snapshotDir: Path,
    private val errorSink: Consumer<String>? = null
) : NativePsiSession.ParseExecutor {

    private val failures = AtomicLong(0)

    override fun requestParse(docId: Long, documentVersion: Long, text: String) {
        require(docId == session.sessionDocumentId()) {
            "bridge session documentId mismatch: $docId != ${session.sessionDocumentId()}"
        }
        val future: CompletableFuture<dev.remotepsi.runtime.RuntimeSupport.SnapshotDescriptor> =
            runtime.requestSnapshot(docId, documentVersion, text, snapshotDir)
        future.whenComplete { desc, err ->
            if (err != null) {
                failures.incrementAndGet()
                errorSink?.accept("requestSnapshot(dv=$documentVersion) failed: $err")
                return@whenComplete
            }
            // marshal 到 EDT 写锁：版本闸门 + 换代建树都必须在 EDT，避免后台建 PSI
            ApplicationManager.getApplication().invokeLater {
                WriteCommandAction.runWriteCommandAction(project) {
                    try {
                        if (desc.source != null) {
                            session.onSnapshotReady(desc.documentVersion, desc.snapshotId, desc.source)
                        } else {
                            session.onSnapshotReady(desc.documentVersion, desc.snapshotId, desc.snapshotPath)
                        }
                    } catch (e: Exception) {
                        failures.incrementAndGet()
                        errorSink?.accept("onSnapshotReady(dv=${desc.documentVersion}) failed: $e")
                    }
                }
            }
        }
    }

    fun failureCount(): Long = failures.get()
}
