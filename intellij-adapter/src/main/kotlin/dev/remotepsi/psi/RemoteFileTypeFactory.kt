package dev.remotepsi.psi

import com.intellij.openapi.fileTypes.FileTypeConsumer
import com.intellij.openapi.fileTypes.FileTypeFactory
import org.jetbrains.annotations.NotNull

/**
 * 通过平台 EP 注册远程源文件类型：
 *  - .rpsi：通用 Remote PSI 快照；
 *  - .gx：GX 源文件（gox-core 统一语义），归属同一个 RemotePSI 语言单例，
 *    复用全部 language="RemotePSI" 扩展点，仅靠 Snapshot.languageId=6 分发语义后端。
 */
class RemoteFileTypeFactory : FileTypeFactory() {
    override fun createFileTypes(@NotNull consumer: FileTypeConsumer) {
        consumer.consume(RemoteFileType.INSTANCE, RemoteFileType.INSTANCE.defaultExtension)
        consumer.consume(GxFileType.INSTANCE, GxFileType.INSTANCE.defaultExtension)
    }
}
