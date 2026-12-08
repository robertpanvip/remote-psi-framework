// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— PSI 方法门面。
//
// 2026-12-09：由 Java 改写为 Kotlin。Kotlin 维护 PSI 树，本门面把 PSI 方法全 byId 化。
// 命名严格对齐 PSI 原生方法：原名 + ById 后缀，例如
//   getParent() -> getParentById(id)      getNextSibling() -> getNextSiblingById(id)
//   resolve()   -> resolveById(id)        getReferences()  -> getReferencesById(id)
// 参数是 id，返回值里的 PSI 元素也是 id，没有 PsiElement 逃逸到 Go。
//
// 归属决策（用户确认 2026-12-09）：resolveById/getReferencesById 留在 Kotlin 侧——
// 树由 Kotlin 维护，PsiReference.resolve 是 IDEA 原生能力，这正是「发命令给 Kotlin
// 让他操作树」的正确分工。Go 只发 id 命令、收 id 结果。
//
// 语言解耦：本门面不写任何语言语义。引用的构造方式通过 ReferenceProvider 注入，
// 默认走 PsiElement.getReferences()（IDEA 标准机制）；Simple 语言在叶子 token 上
// 的引用由 PsiReferenceContributor 贡献、某些平台路径不进 getReferences()，测试时
// 显式注入 SemanticUtil::referencesFor 对齐。真实插件里由语言扩展点自然提供。
package org.intellij.sdk.language.semantic

import com.intellij.lang.ASTNode
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReference
import com.intellij.psi.util.PsiTreeUtil

class PsiByIdService @JvmOverloads constructor(
    private val reg: PsiHandleRegistry,
    private val refProvider: ReferenceProvider = ReferenceProvider { e -> e.references }
) {
    /** 引用来源：默认纯 PSI（IDEA 标准）；语言侧可注入自定义贡献逻辑。 */
    fun interface ReferenceProvider {
        fun referencesFor(e: PsiElement): Array<PsiReference>?
    }

    /** 暴露注册表（显式函数，Java 侧方法名与原 API 一致）。 */
    fun registry(): PsiHandleRegistry = reg

    // ── 导航方法：返回 PSI 元素的地方一律返回 id ──────────────────────────────

    /** PsiElement.getParent() -> getParentById(id)。 */
    fun getParentById(id: Long): Long {
        val node = astOf(id) ?: return PsiHandleRegistry.NULL_ID
        val p = node.treeParent ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(p.psi)
    }

    /** PsiElement.getChildren() -> getChildrenById(id)（走 AST，完整含叶子 token）。 */
    fun getChildrenById(id: Long): LongArray {
        val node = astOf(id) ?: return LongArray(0)
        val out = ArrayList<Long>()
        var c = node.firstChildNode
        while (c != null) {
            val psi = c.psi
            if (psi != null) out.add(reg.idOf(psi))
            c = c.treeNext
        }
        return LongArray(out.size) { i -> out[i] }
    }

    /** PsiElement.getFirstChild() -> getFirstChildById(id)。 */
    fun getFirstChildById(id: Long): Long {
        val c = astOf(id)?.firstChildNode ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(c.psi)
    }

    /** PsiElement.getLastChild() -> getLastChildById(id)。 */
    fun getLastChildById(id: Long): Long {
        val c = astOf(id)?.lastChildNode ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(c.psi)
    }

    /** PsiElement.getNextSibling() -> getNextSiblingById(id)。 */
    fun getNextSiblingById(id: Long): Long {
        val s = astOf(id)?.treeNext ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(s.psi)
    }

    /** PsiElement.getPrevSibling() -> getPrevSiblingById(id)。 */
    fun getPrevSiblingById(id: Long): Long {
        val s = astOf(id)?.treePrev ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(s.psi)
    }

    /** PsiElement.getContainingFile() -> getContainingFileById(id)。 */
    fun getContainingFileById(id: Long): Long {
        val e = reg[id] ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(e.containingFile)
    }

    /** PsiTreeUtil.findChildrenOfType(root, Class) -> findChildrenOfTypeById(id, typeName)。 */
    @Suppress("UNCHECKED_CAST")
    fun findChildrenOfTypeById(id: Long, typeName: String): LongArray {
        val e = reg[id] ?: return LongArray(0)
        val clazz = try {
            Class.forName(typeName)
        } catch (ex: ClassNotFoundException) {
            return LongArray(0)
        }
        val found = PsiTreeUtil.findChildrenOfType(
            e, clazz.asSubclass(PsiElement::class.java) as Class<out PsiElement>
        )
        return LongArray(found.size) { i -> reg.idOf(found.elementAt(i)) }
    }

    private fun astOf(id: Long): ASTNode? = reg.node(id)

    // ── 语义方法：PSI 插件功能的核心，全部 id 化 ───────────────────────────────

    private fun refsOf(e: PsiElement): Array<PsiReference> =
        refProvider.referencesFor(e) ?: PsiReference.EMPTY_ARRAY

    /** PsiReference.resolve() -> resolveById(id)：引用元素 id → 声明元素 id。 */
    fun resolveById(id: Long): Long {
        val e = reg[id] ?: return PsiHandleRegistry.NULL_ID
        for (ref in refsOf(e)) {
            val target = ref.resolve() ?: continue
            return reg.idOf(target)
        }
        return PsiHandleRegistry.NULL_ID
    }

    /** FindUsages / getReferences() -> getReferencesById(id)：声明 id → 引用元素 id[]。 */
    fun getReferencesById(id: Long): LongArray {
        val target = reg[id] ?: return LongArray(0)
        val out = ArrayList<Long>()
        for (e in allElements()) {
            if (e === target) continue
            for (ref in refsOf(e)) {
                if (target == ref.resolve()) {
                    out.add(reg.idOf(e))
                    break
                }
            }
        }
        return LongArray(out.size) { i -> out[i] }
    }

    /** PsiReference.isReferenceTo() -> isReferenceToById(id, targetId)。 */
    fun isReferenceToById(id: Long, targetId: Long): Boolean =
        resolveById(id) == targetId && id != PsiHandleRegistry.NULL_ID

    private fun allElements(): List<PsiElement> {
        val out = ArrayList<PsiElement>(reg.size())
        for (i in 0 until reg.size()) {
            val e = reg[i.toLong()]
            if (e != null) out.add(e)
        }
        return out
    }

    // ── 标量辅助：不是 PSI 元素，Go 本地 Snapshot 已携带，仅用于对照断言 ───────

    /** PsiElement.getTextRange() -> getTextRangeById(id)。 */
    fun getTextRangeById(id: Long): IntArray {
        val e = reg[id] ?: return intArrayOf(-1, -1)
        val r: TextRange = e.textRange
        return intArrayOf(r.startOffset, r.endOffset)
    }

    /** ASTNode.getElementType() -> getElementTypeById(id)。 */
    fun getElementTypeById(id: Long): String {
        val node = reg.node(id) ?: return ""
        return node.elementType.toString()
    }

    /** PsiNamedElement.getName() -> getNameById(id)。 */
    fun getNameById(id: Long): String? {
        val e = reg[id] ?: return null
        return (e as? PsiNamedElement)?.name
    }

    /** PsiElement.getText() -> getTextById(id)。 */
    fun getTextById(id: Long): String = reg[id]?.text ?: ""
}
