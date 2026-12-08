// Snapshot → 构建协议转换器（硬切生产路径，零语言语义）。
//
// Snapshot ABI v2 的节点表已编码完整结构：
//   - 每节点有 typeId（结构类型）、flags（FLAG_LEAF/NAMED/REFERENCE）、ParentID、
//     name（标识符文本）、UTF-16 偏移；
//   - ParentID → 父子关系，紧凑数组下标 → 兄弟顺序。
//
// 本转换器前序遍历节点表，生成与 emitbuild 等价的 BuildProtocol（SRC/TOK/EVT）：
//   - 复合节点（!FLAG_LEAF）→ START(typeName) ... END(typeName)
//   - 叶子节点（FLAG_LEAF）→ 一条 TOK + 一条 ADV
// typeName 用 "TYPE_<typeId>" 稳定编码——Kotlin 侧零语言语义，语义分类由 Go 侧
// 按数字 typeId 经 byId 的 findChildrenOfTypeById 完成（换语言只改 Go 发射端）。
//
// 这复用了阶段 1 的通用 PsiBuilder 链路（RemoteElementTypes/Parser/Lexer），
// 唯一变化是协议来源从 emitbuild 文本换成 Snapshot 节点表——Go 侧零改动。
package dev.remotepsi.nativeast

import dev.remotepsi.reader.SnapshotReader
import java.util.Base64

object SnapshotTreeBuilder {

    /** 协议中的叶子 token（elementType 由 typeId 名解析）。 */
    private data class Tok(val type: com.intellij.psi.tree.IElementType, val start: Int, val end: Int)

    /**
     * 从 Snapshot 节点表构造完整 BuildProtocol。
     *
     * 前序遍历按 Snapshot 的 firstChildIndex/nextSiblingIndex 链进行——与影子 PSI
     * 的 AST 前序完全一致，保证 id 分配顺序稳定。
     */
    @JvmStatic
    fun toProtocol(reader: SnapshotReader): BuildProtocol {
        val src = reader.sourceText().toString()
        val tokens = ArrayList<ProtocolToken>()
        val events = ArrayList<BuildEvent>()

        val rootIndex = reader.rootNodeIndex
        if (rootIndex < 0 || rootIndex >= reader.nodeTableCount) {
            throw IllegalStateException("invalid root index: $rootIndex")
        }
        emitNode(reader, rootIndex, tokens, events)

        // 用私有构造器构造 BuildProtocol（源码 + token 流 + 事件流）。
        return BuildProtocol.create(src, tokens, events)
    }

    /** 前序发射一个节点及其子树。 */
    private fun emitNode(
        reader: SnapshotReader,
        index: Long,
        tokens: MutableList<ProtocolToken>,
        events: MutableList<BuildEvent>
    ) {
        val node = reader.nodeAt(index)
        if (!node.isValid()) return
        val typeName = typeNameOf(node.typeId())
        val start = node.startUtf16()
        val end = node.endUtf16()
        val isLeaf = (node.flags() and SnapshotReader.FLAG_LEAF) != 0

        if (isLeaf) {
            // 叶子 token：注册一条 TOK（供 Lexer），并发一条 ADV 事件。
            tokens.add(ProtocolToken(RemoteElementTypes.token(typeName), start, end))
            events.add(BuildEvent(EventKind.ADV, typeName, start, end))
            return
        }

        // 复合节点：START → 递归孩子 → END。
        events.add(BuildEvent(EventKind.START, typeName, start, end))
        var child = node.firstChildIndex()
        val seen = HashSet<Long>()
        while (child != SnapshotReader.INVALID_INDEX && child >= 0 && child < reader.nodeTableCount) {
            if (!seen.add(child)) break // 防御环：SnapshotValidator 已校验，这里双保险
            emitNode(reader, child, tokens, events)
            child = reader.nodeAt(child).nextSiblingIndex()
        }
        events.add(BuildEvent(EventKind.END, typeName, start, end))
    }

    /** typeId → 稳定 elementType 名。零语言语义：只用数字编码。 */
    private fun typeNameOf(typeId: Int): String = "TYPE_$typeId"
}
