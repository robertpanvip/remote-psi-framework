// 研究分支 research/pk-builder-native-ast：语义扩展点 —— RenameProcessor。
// 重命名 PROPERTY 时：PsiNamedElement.setName 改 KEY，同时把所有引用该 KEY 的
// VALUE 通过 PsiReference.handleElementRename 同步 —— 全程在原生 AST 上做文本编辑。
package org.intellij.sdk.language.semantic;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import com.intellij.refactoring.rename.RenamePsiElementProcessor;
import org.jetbrains.annotations.NotNull;

public class SimpleSemanticRenameProcessor extends RenamePsiElementProcessor {
    @Override
    public boolean canProcessElement(@NotNull PsiElement element) {
        return element instanceof SimplePropertyElement;
    }

    /** 供测试直接调用的纯逻辑：重命名 + 同步所有 VALUE 引用。 */
    public int renameWithRefs(@NotNull SimplePropertyElement property, @NotNull String newName) {
        String oldName = property.getName();
        property.setName(newName);
        int changed = 0;
        if (oldName == null) return 0;
        PsiElement file = property.getContainingFile();
        if (!(file instanceof PsiFile)) return 0;
        for (PsiElement value : SemanticUtil.findReferences((PsiFile) file, oldName)) {
            for (PsiReference ref : SemanticUtil.referencesFor(value)) {
                ref.handleElementRename(newName);
                changed++;
                break;
            }
        }
        return changed;
    }
}
