package dev.remotepsi.psi;

import com.intellij.openapi.fileTypes.FileTypeConsumer;
import com.intellij.openapi.fileTypes.FileTypeFactory;
import org.jetbrains.annotations.NotNull;

/** 通过平台 EP 注册 .rpsi 文件类型。 */
public final class RemoteFileTypeFactory extends FileTypeFactory {
    @Override
    public void createFileTypes(@NotNull FileTypeConsumer consumer) {
        consumer.consume(RemoteFileType.INSTANCE, RemoteFileType.INSTANCE.getDefaultExtension());
    }
}
