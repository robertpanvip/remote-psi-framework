// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— PSI 方法门面。
//
// 用户要求：把 PSI 的方法全部改成 byId，Go 只传 id、只得到 id。
// 命名严格对齐 PSI 原生方法：原名 + ById 后缀，例如
//   getParent() -> getParentById(id)      getNextSibling() -> getNextSiblingById(id)
//   resolve()   -> resolveById(id)        getReferences()  -> getReferencesById(id)
// 参数是 id，返回值里的 PSI 元素也是 id，没有 PsiElement 逃逸到 Go。
//
// range/type/name 这类标量不属于「PSI 元素」，Go 本地 Snapshot 的 NodeRecord 已携带，
// 这里提供 getXxxById 仅用于对拍验证（见 PsiByIdHandleTest）。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.ASTNode;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.util.PsiTreeUtil;

import java.util.ArrayList;
import java.util.List;

public final class PsiByIdService {
    private final PsiHandleRegistry reg;

    public PsiByIdService(PsiHandleRegistry reg) {
        this.reg = reg;
    }

    public PsiHandleRegistry registry() { return reg; }

    // ── 导航方法：返回 PSI 元素的地方一律返回 id ──────────────────────────────

    /** PsiElement.getParent() -> getParentById(id)。 */
    public long getParentById(long id) {
        ASTNode node = astOf(id);
        ASTNode p = node == null ? null : node.getTreeParent();
        return p == null ? PsiHandleRegistry.NULL_ID : reg.idOf(p.getPsi());
    }

    /** PsiElement.getChildren() -> getChildrenById(id)（走 AST，完整含叶子 token）。 */
    public long[] getChildrenById(long id) {
        ASTNode node = astOf(id);
        if (node == null) return new long[0];
        List<Long> out = new ArrayList<>();
        for (ASTNode c = node.getFirstChildNode(); c != null; c = c.getTreeNext()) {
            PsiElement psi = c.getPsi();
            if (psi != null) out.add(reg.idOf(psi));
        }
        long[] arr = new long[out.size()];
        for (int i = 0; i < out.size(); i++) arr[i] = out.get(i);
        return arr;
    }

    /** PsiElement.getFirstChild() -> getFirstChildById(id)。 */
    public long getFirstChildById(long id) {
        ASTNode node = astOf(id);
        ASTNode c = node == null ? null : node.getFirstChildNode();
        return c == null ? PsiHandleRegistry.NULL_ID : reg.idOf(c.getPsi());
    }

    /** PsiElement.getLastChild() -> getLastChildById(id)。 */
    public long getLastChildById(long id) {
        ASTNode node = astOf(id);
        ASTNode c = node == null ? null : node.getLastChildNode();
        return c == null ? PsiHandleRegistry.NULL_ID : reg.idOf(c.getPsi());
    }

    /** PsiElement.getNextSibling() -> getNextSiblingById(id)。 */
    public long getNextSiblingById(long id) {
        ASTNode node = astOf(id);
        ASTNode s = node == null ? null : node.getTreeNext();
        return s == null ? PsiHandleRegistry.NULL_ID : reg.idOf(s.getPsi());
    }

    /** PsiElement.getPrevSibling() -> getPrevSiblingById(id)。 */
    public long getPrevSiblingById(long id) {
        ASTNode node = astOf(id);
        ASTNode s = node == null ? null : node.getTreePrev();
        return s == null ? PsiHandleRegistry.NULL_ID : reg.idOf(s.getPsi());
    }

    /** PsiElement.getContainingFile() -> getContainingFileById(id)。 */
    public long getContainingFileById(long id) {
        PsiElement e = reg.get(id);
        return e == null ? PsiHandleRegistry.NULL_ID : reg.idOf(e.getContainingFile());
    }

    /** PsiTreeUtil.findChildrenOfType(root, Class) -> findChildrenOfTypeById(id, typeName)。 */
    public long[] findChildrenOfTypeById(long id, String typeName) {
        PsiElement e = reg.get(id);
        if (e == null) return new long[0];
        Class<?> clazz;
        try {
            clazz = Class.forName(typeName);
        } catch (ClassNotFoundException ex) {
            return new long[0];
        }
        java.util.Collection<? extends PsiElement> found =
                PsiTreeUtil.findChildrenOfType(e, clazz.asSubclass(PsiElement.class));
        long[] out = new long[found.size()];
        int i = 0;
        for (PsiElement f : found) out[i++] = reg.idOf(f);
        return out;
    }

    private ASTNode astOf(long id) {
        return reg.node(id);
    }

    // ── 语义方法：PSI 插件功能的核心，全部 id 化 ───────────────────────────────

    /**
     * 取元素的引用数组。Simple 语言的 VALUE 是叶子 token，PsiReferenceContributor
     * 的引用在某些平台路径下不进 getReferences()，故回退到语义层的确定性构造
     * （与 SemanticEcosystemTest 中通过的 7/7 引用测试完全一致）。
     */
    private PsiReference[] refsOf(PsiElement e) {
        PsiReference[] refs = e.getReferences();
        if (refs != null && refs.length > 0) return refs;
        return SemanticUtil.referencesFor(e);
    }

    /** PsiReference.resolve() -> resolveById(id)：引用元素 id → 声明元素 id。 */
    public long resolveById(long id) {
        PsiElement e = reg.get(id);
        if (e == null) return PsiHandleRegistry.NULL_ID;
        for (PsiReference ref : refsOf(e)) {
            PsiElement target = ref.resolve();
            if (target != null) return reg.idOf(target);
        }
        return PsiHandleRegistry.NULL_ID;
    }

    /** FindUsages / getReferences() -> getReferencesById(id)：声明 id → 引用元素 id[]。 */
    public long[] getReferencesById(long id) {
        PsiElement target = reg.get(id);
        if (target == null) return new long[0];
        List<Long> out = new ArrayList<>();
        for (PsiElement e : allElements()) {
            if (e == target) continue;
            for (PsiReference ref : refsOf(e)) {
                if (target.equals(ref.resolve())) {
                    out.add(reg.idOf(e));
                    break;
                }
            }
        }
        long[] arr = new long[out.size()];
        for (int i = 0; i < out.size(); i++) arr[i] = out.get(i);
        return arr;
    }

    /** PsiReference.isReferenceTo() -> isReferenceToById(id, targetId)。 */
    public boolean isReferenceToById(long id, long targetId) {
        return resolveById(id) == targetId && id != PsiHandleRegistry.NULL_ID;
    }

    private List<PsiElement> allElements() {
        List<PsiElement> out = new ArrayList<>(reg.size());
        for (long i = 0; i < reg.size(); i++) {
            PsiElement e = reg.get(i);
            if (e != null) out.add(e);
        }
        return out;
    }

    // ── 标量辅助：不是 PSI 元素，Go 本地 Snapshot 已携带，仅用于对照断言 ───────

    /** PsiElement.getTextRange() -> getTextRangeById(id)。 */
    public int[] getTextRangeById(long id) {
        PsiElement e = reg.get(id);
        if (e == null) return new int[]{-1, -1};
        TextRange r = e.getTextRange();
        return new int[]{r.getStartOffset(), r.getEndOffset()};
    }

    /** ASTNode.getElementType() -> getElementTypeById(id)。 */
    public String getElementTypeById(long id) {
        ASTNode node = reg.node(id);
        return node == null ? "" : String.valueOf(node.getElementType());
    }

    /** PsiNamedElement.getName() -> getNameById(id)。 */
    public String getNameById(long id) {
        PsiElement e = reg.get(id);
        if (e instanceof PsiNamedElement) return ((PsiNamedElement) e).getName();
        return null;
    }

    /** PsiElement.getText() -> getTextById(id)。 */
    public String getTextById(long id) {
        PsiElement e = reg.get(id);
        return e == null ? "" : e.getText();
    }
}
