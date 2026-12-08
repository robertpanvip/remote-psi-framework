// 研究分支 research/pk-builder-native-ast：语义扩展点 —— Annotator。
// 对无法解析到 PROPERTY 声明的 VALUE 报 error（未解析引用）。
// 完全基于原生 AST + PsiReference.resolve()，零 RPC、零代理。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiReference;
import org.jetbrains.annotations.NotNull;

public class SimpleSemanticAnnotator implements Annotator {
    @Override
    public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        String error = unresolvedError(element);
        if (error != null) holder.createErrorAnnotation(element, error);
    }

    /** 可独立测试的逻辑：未解析 VALUE 返回错误消息，否则返回 null。 */
    public static String unresolvedError(PsiElement element) {
        if (!SemanticUtil.isValue(element)) return null;
        for (PsiReference ref : SemanticUtil.referencesFor(element)) {
            if (ref.resolve() != null) return null;
        }
        return "Unresolved property: " + element.getText();
    }
}
