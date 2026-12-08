// 研究分支 research/pk-builder-native-ast：语义生态 PoC。
// Simple 语言语义（与官方 Simple Language 教程一致）：VALUE token 引用同文件中
// 同名 KEY 的 PROPERTY 声明。所有查询都基于原生 AST + PsiTreeUtil，零 RPC。
//
// 重要：VALUE/KEY 是叶子 token，IntelliJ 一律用 LeafPsiElement 包装（createElement
// 只对复合节点生效）。因此 VALUE 的引用通过 PsiReferenceContributor 贡献，
// 判定用 elementType 而非具体 PSI 类；PROPERTY 是复合节点，可被具体 PSI 类分派。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import org.intellij.sdk.language.psi.SimpleTypes;

import java.util.ArrayList;
import java.util.List;

public final class SemanticUtil {
    private SemanticUtil() {}

    public static boolean isValue(PsiElement e) {
        if (e == null || e.getNode() == null) return false;
        return e.getNode().getElementType() == SimpleTypes.VALUE;
    }

    /** 直接构造 VALUE 的引用对象（与 PsiReferenceContributor 贡献的是同一实现），
     *  用于绕过叶子节点引用缓存、在测试中确定性地验证引用语义。 */
    public static com.intellij.psi.PsiReference[] referencesFor(PsiElement value) {
        if (!isValue(value)) return com.intellij.psi.PsiReference.EMPTY_ARRAY;
        return new com.intellij.psi.PsiReference[]{new SimpleValueReference(value)};
    }

    /** PROPERTY 的 KEY 文本（声明名）；无 KEY 子节点时返回 null。 */
    public static String keyText(PsiElement property) {
        if (property == null || property.getNode() == null) return null;
        ASTNode keyNode = property.getNode().findChildByType(SimpleTypes.KEY);
        return keyNode == null ? null : keyNode.getText();
    }

    /** 在 VALUE 所属文件内解析同名 PROPERTY 声明。 */
    public static SimplePropertyElement resolveValue(PsiElement value) {
        if (!isValue(value)) return null;
        String name = value.getText();
        PsiFile file = value.getContainingFile();
        if (file == null || name == null) return null;
        for (SimplePropertyElement p : PsiTreeUtil.findChildrenOfType(file, SimplePropertyElement.class)) {
            if (name.equals(keyText(p))) return p;
        }
        return null;
    }

    /** 文件内所有 VALUE 文本等于 name 的引用（叶子节点）。 */
    public static List<PsiElement> findReferences(PsiFile file, String name) {
        List<PsiElement> out = new ArrayList<>();
        if (file == null || name == null) return out;
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(file, PsiElement.class)) {
            if (isValue(e) && name.equals(e.getText())) out.add(e);
        }
        return out;
    }
}
