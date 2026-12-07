package dev.remotepsi.psi;

import com.intellij.codeInsight.completion.CompletionContributor;
import com.intellij.codeInsight.completion.CompletionParameters;
import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.psi.PsiFile;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

/**
 * 远程 PSI 补全 Contributor。
 *
 * <p>约束：补全候选由 Go 后端（tsgo）异步预取，EDT/Read Action 内只查本地缓存。
 * 本 Contributor 不发同步 RPC、不做网络 I/O。
 */
public final class RemoteCompletionContributor extends CompletionContributor {
    @Override
    public void fillCompletionVariants(@NotNull CompletionParameters parameters,
                                       @NotNull CompletionResultSet result) {
        PsiFile file = parameters.getOriginalFile();
        if (!(file instanceof RemotePsiFile remoteFile)) return;
        RemotePsiFactory factory = remoteFile.getFactory();
        if (factory == null) return;
        SnapshotReader snapshot = factory.getSnapshot();
        SemanticRpcClient rpc = factory.getRpc();
        if (rpc == null) return;
        String uri = remoteFile.getVirtualFile() == null
                ? remoteFile.getName() : remoteFile.getVirtualFile().getUrl();
        SemanticRpcClient.CompletionItem[] items = rpc.complete(
                snapshot.snapshotId, snapshot.documentVersion,
                parameters.getOffset(), uri);
        for (SemanticRpcClient.CompletionItem item : items) {
            result.addElement(LookupElementBuilder.create(item.label)
                    .withPresentableText(item.label)
                    .withTypeText(item.detail, true));
        }
    }
}
