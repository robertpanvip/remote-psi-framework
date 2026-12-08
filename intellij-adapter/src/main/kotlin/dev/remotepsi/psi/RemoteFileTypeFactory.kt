package dev.remotepsi.psi

import com.intellij.openapi.fileTypes.FileTypeConsumer
import com.intellij.openapi.fileTypes.FileTypeFactory
import org.jetbrains.annotations.NotNull

/** 通过平台 EP 注册 .rpsi 文件类型。 */
class RemoteFileTypeFactory : FileTypeFactory() {
    override fun createFileTypes(@NotNull consumer: FileTypeConsumer) {
        consumer.consume(RemoteFileType.INSTANCE, RemoteFileType.INSTANCE.defaultExtension)
    }
}
