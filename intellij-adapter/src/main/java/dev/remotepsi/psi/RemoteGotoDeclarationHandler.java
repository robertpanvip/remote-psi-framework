package dev.remotepsi.psi;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import org.jetbrains.annotations.Nullable;

/**
 * 通过平台 goto-declaration EP 暴露远程语义导航（硬切后操作原生 PSI 树）。
 *
 * <p>只从语义 RPC 的已缓存解析结果取目标；不发起同步 Go RPC，不在 EDT 等待。
 * 两类目标：
 * <ul>
 *   <li>同文档符号：目标 nodeId 由 {@link NativeTreeIndexer} 反查到原生元素；</li>
 *   <li>跨包/std 符号（如 fmt.Sprintf）：无同文档定义边，回退到预取的跨文件定义
 *       缓存，跳到 GOROOT 真实声明文件。</li>
 * </ul>
 */
public final class RemoteGotoDeclarationHandler implements GotoDeclarationHandler {
    @Override
    public PsiElement @Nullable [] getGotoDeclarationTargets(PsiElement source,
                                                             int offset,
                                                             Editor editor) {
        if (source == null) return null;
        RemotePsiContext ctx = RemotePsiContext.of(source);
        if (ctx == null) return null;

        // 1) 同文档定义：走精确语义图 resolve（零 RPC，读本地缓存）。
        PsiElement sameFile = RemotePsiContext.resolveElement(source);
        if (sameFile != null) return new PsiElement[]{sameFile};

        // 2) std/GOROOT 外部符号：resolve 无定义边时，查预取的跨文件定义缓存。
        //    缓存 key 是语义 token 起点 startUtf16；优先用元素起点（与 hover 命中规则
        //    一致），光标 offset 兜底（光标落在标识符中间时元素起点更准）。
        String uri = source.getContainingFile() != null
                && source.getContainingFile().getVirtualFile() != null
                ? source.getContainingFile().getVirtualFile().getUrl() : null;
        int elementStart = source.getTextRange() == null ? offset : source.getTextRange().getStartOffset();
        SemanticRpcClient.FileDefinition def =
                ctx.getRpc().definition(ctx.getSnapshotId(), ctx.getDocumentVersion(), elementStart, uri);
        if (def == null && elementStart != offset) {
            def = ctx.getRpc().definition(ctx.getSnapshotId(), ctx.getDocumentVersion(), offset, uri);
        }
        if (def == null || !def.isExternal()) return null;
        PsiElement ext = ExternalDefinitionTarget.resolve(source.getProject(), def);
        return ext == null ? null : new PsiElement[]{ext};
    }
}
