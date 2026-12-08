// 研究分支 research/pk-builder-native-ast：语义扩展点 —— GotoDeclarationHandler。
// Ctrl+B 从 VALUE 跳到同名 PROPERTY 声明，走 PsiReference.resolve()。
package org.intellij.sdk.language.semantic;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiReference;
import org.jetbrains.annotations.Nullable;

public class SimpleSemanticGotoHandler implements GotoDeclarationHandler {
    @Override
    public PsiElement[] getGotoDeclarationTargets(@Nullable PsiElement sourceElement,
                                                   int offset, Editor editor) {
        if (!SemanticUtil.isValue(sourceElement)) return PsiElement.EMPTY_ARRAY;
        for (PsiReference ref : SemanticUtil.referencesFor(sourceElement)) {
            PsiElement target = ref.resolve();
            if (target != null) return new PsiElement[]{target};
        }
        return PsiElement.EMPTY_ARRAY;
    }
}
