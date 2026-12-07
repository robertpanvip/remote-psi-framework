package dev.remotepsi.psi;

import com.intellij.lang.documentation.DocumentationProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiNamedElement;
import org.jetbrains.annotations.Nullable;

/**
 * 方案 A：悬停文档 EP。只展示 Snapshot 已知信息（名称、类型、文本），零 RPC。
 * 语义文档（tsgo hover）列为后续，不在方案 A 范围。
 */
public final class RemoteDocumentationProvider implements DocumentationProvider {
    @Override
    public @Nullable String getQuickNavigateInfo(PsiElement element, PsiElement originalElement) {
        if (!(element instanceof RemotePsiElement)) return null;
        RemotePsiElement e = (RemotePsiElement) element;
        String name = e instanceof PsiNamedElement ? ((PsiNamedElement) e).getName() : null;
        String kind = kindOf(e.getTypeId());
        StringBuilder sb = new StringBuilder("<b>").append(kind).append("</b>");
        if (name != null && !name.isEmpty()) sb.append(" <code>").append(escape(name)).append("</code>");
        sb.append("<br/>Remote PSI · snapshot ").append(Long.toUnsignedString(e.getFactory().getSnapshotId()));
        return sb.toString();
    }

    @Override
    public @Nullable String generateDoc(PsiElement element, PsiElement originalElement) {
        return getQuickNavigateInfo(element, originalElement);
    }

    private static String kindOf(int typeId) {
        if (typeId == RemotePsiFactory.TYPE_FUNCTION) return "function";
        if (typeId == RemotePsiFactory.TYPE_PARAM) return "parameter";
        if (typeId == RemotePsiFactory.TYPE_IDENTIFIER) return "identifier";
        return "symbol";
    }

    private static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
