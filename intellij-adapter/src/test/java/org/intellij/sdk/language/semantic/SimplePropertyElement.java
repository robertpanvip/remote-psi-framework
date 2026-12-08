// 研究分支 research/pk-builder-native-ast：具体 PSI 类。
// PROPERTY 节点实现 PsiNamedElement —— 这是 Rename/FindUsages/StructureView 的契约基础。
// 关键：本类由 Go 事件驱动的原生 ASTNode 构造，无任何远程代理。
package org.intellij.sdk.language.semantic;

import com.intellij.extapi.psi.ASTWrapperPsiElement;
import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.impl.source.tree.Factory;
import com.intellij.psi.impl.source.tree.SharedImplUtil;
import com.intellij.util.IncorrectOperationException;
import org.intellij.sdk.language.psi.SimpleTypes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class SimplePropertyElement extends ASTWrapperPsiElement implements PsiNamedElement {
    public SimplePropertyElement(@NotNull ASTNode node) {
        super(node);
    }

    @Override
    public @Nullable String getName() {
        return SemanticUtil.keyText(this);
    }

    /** 重命名：替换 KEY 子节点为新的 leaf， VALUE 引用随后由 rename 处理器同步。 */
    @Override
    public PsiElement setName(@NotNull String newName) throws IncorrectOperationException {
        ASTNode keyNode = getNode().findChildByType(SimpleTypes.KEY);
        if (keyNode == null) throw new IncorrectOperationException("PROPERTY has no KEY child");
        ASTNode newKey = Factory.createSingleLeafElement(
                SimpleTypes.KEY, newName,
                SharedImplUtil.findCharTableByTree(getNode()), getManager());
        getNode().replaceChild(keyNode, newKey);
        return this;
    }

    /** 官方 PsiNamedElement 在部分版本提供 getNameIdentifier；此处保留为辅助方法。 */
    public PsiElement getNameIdentifier() {
        ASTNode keyNode = getNode().findChildByType(SimpleTypes.KEY);
        return keyNode == null ? null : keyNode.getPsi();
    }

    @Override
    public String toString() {
        return "SimpleProperty:" + getName();
    }
}
