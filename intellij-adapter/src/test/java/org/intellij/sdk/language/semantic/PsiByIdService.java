// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— PSI 方法门面。
//
// 用户要求：把 PSI 的方法全部改成 byId，Go 只传 id、只得到 id。
// 本类把原生 PSI 的导航/语义方法全部改造成「参数是 id，返回值里的 PSI 元素也是 id」：
//
//   parent(id) -> id             对应 PsiElement.getParent()
//   children(id) -> id[]         对应 PsiElement.getChildren()
//   firstChild/lastChild/...    对应 PsiElement.getFirstChild() 等
//   resolve(id) -> id            对应 PsiReference.resolve()
//   references(id) -> id[]       对应 FindUsages（所有 resolve 到 id 的引用元素）
//   findChildrenOfType(id,type)  对应 PsiTreeUtil.findChildrenOfType
//   containingFile(id) -> id     对应 PsiElement.getContainingFile()
//
// 关键：所有「返回 PSI 元素」的位置都是 long id，没有 PsiElement 逃逸到 Go。
// range/type/name 这类标量不属于「PSI 元素」，Go 本地 Snapshot 的 NodeRecord 已携带，
// 这里提供仅用于对拍验证（见 PsiByIdHandleTest）。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.ASTNode;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.util.PsiTreeUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class PsiByIdService {
    private final PsiHandleRegistry reg;

    public PsiByIdService(PsiHandleRegistry reg) {
        this.reg = reg;
    }

    public PsiHandleRegistry registry() { return reg; }

    // ── 导航方法：返回 PSI 元素的地方一律返回 id ──────────────────────────────

    /** PsiElement.getParent() 的 byId 版（走 AST 树父节点）。 */
    public long parent(long id) {
        ASTNode node = astOf(id);
        ASTNode p = node == null ? null : node.getTreeParent();
        return p == null ? PsiHandleRegistry.NULL_ID : reg.idOf(p.getPsi());
    }

    /** PsiElement.getChildren() 的 byId 版（走 AST，完整含叶子 token）。 */
    public long[] children(long id) {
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

    public long firstChild(long id) {
        ASTNode node = astOf(id);
        ASTNode c = node == null ? null : node.getFirstChildNode();
        return c == null ? PsiHandleRegistry.NULL_ID : reg.idOf(c.getPsi());
    }

    public long lastChild(long id) {
        ASTNode node = astOf(id);
        ASTNode c = node == null ? null : node.getLastChildNode();
        return c == null ? PsiHandleRegistry.NULL_ID : reg.idOf(c.getPsi());
    }

    public long nextSibling(long id) {
        ASTNode node = astOf(id);
        ASTNode s = node == null ? null : node.getTreeNext();
        return s == null ? PsiHandleRegistry.NULL_ID : reg.idOf(s.getPsi());
    }

    public long prevSibling(long id) {
        ASTNode node = astOf(id);
        ASTNode s = node == null ? null : node.getTreePrev();
        return s == null ? PsiHandleRegistry.NULL_ID : reg.idOf(s.getPsi());
    }

    private ASTNode astOf(long id) {
        return reg.node(id);
    }

    /** PsiElement.getContainingFile() 的 byId 版。 */
    public long containingFile(long id) {
        PsiElement e = reg.get(id);
        return e == null ? PsiHandleRegistry.NULL_ID : reg.idOf(e.getContainingFile());
    }

    /** PsiTreeUtil.findChildrenOfType(root, Class) 的 byId 版。typeName 用简单类名。 */
    public long[] findChildrenOfType(long id, String typeName) {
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

    /** PsiReference.resolve() 的 byId 版：引用元素 id → 声明元素 id。 */
    public long resolve(long id) {
        PsiElement e = reg.get(id);
        if (e == null) return PsiHandleRegistry.NULL_ID;
        for (PsiReference ref : refsOf(e)) {
            PsiElement target = ref.resolve();
            if (target != null) return reg.idOf(target);
        }
        return PsiHandleRegistry.NULL_ID;
    }

    /** FindUsages 的 byId 版：声明 id → 所有引用它的元素 id。 */
    public long[] references(long id) {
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

    /** 该 id 对应的元素是否解析到另一 id（PsiReference.isReferenceTo 的 byId 版）。 */
    public boolean isReferenceTo(long id, long targetId) {
        return resolve(id) == targetId && id != PsiHandleRegistry.NULL_ID;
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

    public int[] range(long id) {
        PsiElement e = reg.get(id);
        if (e == null) return new int[]{-1, -1};
        TextRange r = e.getTextRange();
        return new int[]{r.getStartOffset(), r.getEndOffset()};
    }

    public String type(long id) {
        ASTNode node = reg.node(id);
        return node == null ? "" : String.valueOf(node.getElementType());
    }

    public String name(long id) {
        PsiElement e = reg.get(id);
        if (e instanceof PsiNamedElement) return ((PsiNamedElement) e).getName();
        return null;
    }

    public String text(long id) {
        PsiElement e = reg.get(id);
        return e == null ? "" : e.getText();
    }
}
