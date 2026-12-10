// Snapshot → 构建协议转换器（硬切生产路径，零语言语义）。
//
// Snapshot ABI v2 的节点表已编码完整结构：
//   - 每节点有 typeId（结构类型）、flags（FLAG_LEAF/NAMED/REFERENCE）、ParentID、
//     name（标识符文本）、UTF-16 偏移；
//   - ParentID → 父子关系，紧凑数组下标 → 兄弟顺序。
//
// 两条输出路径：
//   - toCompact（生产）：直接物化为 primitive 数组 + elementType 池，零中间对象；
//   - toProtocol（兼容/对比）：旧的 ArrayList<ProtocolToken>/ArrayList<BuildEvent> 对象集合。
// 两者前序遍历顺序、树结构、id 分配完全一致（toCompact 的池下标与 toProtocol 的
// "TYPE_<id>" 名字一一对应，RemoteElementTypes 按名字缓存同一实例）。
package dev.remotepsi.nativeast

import com.intellij.psi.tree.IElementType
import dev.remotepsi.reader.SnapshotReader
import java.util.HashSet

object SnapshotTreeBuilder {

    private val K_START = EventKind.START.ordinal.toByte()
    private val K_ADV = EventKind.ADV.ordinal.toByte()
    private val K_END = EventKind.END.ordinal.toByte()

    /** 可增长 Int 数组（primitive，避免 ArrayList<Int> 的 boxing）。 */
    private class IntStack(initial: Int = 128) {
        var a = IntArray(initial)
        var n = 0
        fun add(v: Int) {
            if (n == a.size) a = a.copyOf(a.size * 2)
            a[n++] = v
        }
        fun trim(): IntArray = a.copyOf(n)
    }

    /** 可增长 ByteArray（事件 kind）。 */
    private class ByteStack(initial: Int = 128) {
        var a = ByteArray(initial)
        var n = 0
        fun add(v: Byte) {
            if (n == a.size) a = a.copyOf(a.size * 2)
            a[n++] = v
        }
        fun trim(): ByteArray = a.copyOf(n)
    }

    /** 显式遍历栈（Long）：替代递归 emit，超深嵌套不依赖 JVM 调用栈。 */
    private class LongStack(initial: Int = 64) {
        var a = LongArray(initial)
        var n = 0
        fun push(v: Long) {
            if (n == a.size) a = a.copyOf(a.size * 2)
            a[n++] = v
        }
        fun pop(): Long = a[--n]
        fun isNotEmpty(): Boolean = n > 0
    }

    /** typeId → 池下标映射扩容；新区间填 -1（0 是合法池下标，不能用作「未映射」哨兵）。 */
    private fun grow(map: IntArray, need: Int): IntArray {
        var cap = map.size
        while (cap <= need) cap *= 2
        val out = IntArray(cap) { -1 }
        System.arraycopy(map, 0, out, 0, map.size)
        return out
    }

    /**
     * 低分配生产路径：Snapshot 节点表 → 紧凑 primitive 协议。
     *
     * 与旧 toProtocol 的关键差异（消除分配热点）：
     *   - seen 集全树共享一份（旧实现每复合节点 new HashSet，几十万节点=几十万 HashSet）；
     *   - typeId → IElementType 池化（旧实现每节点拼 "TYPE_<id>" 字符串）；
     *   - 每节点仅调用一次 nodeAt（旧实现递归 + 兄弟链各一次，NodeView 每次 new）；
     *   - 不创建 ProtocolToken / BuildEvent 对象，直接填 primitive 数组。
     */
    @JvmStatic
    fun toCompact(reader: SnapshotReader): CompactBuildProtocol {
        val count = reader.nodeTableCount
        require(count <= Int.MAX_VALUE) { "node table too large for primitive seen array: $count" }
        val rootIndex = reader.rootNodeIndex
        if (rootIndex < 0 || rootIndex >= count) {
            throw IllegalStateException("invalid root index: $rootIndex")
        }

        val tokType = IntStack()
        val tokStart = IntStack()
        val tokEnd = IntStack()
        val evtKind = ByteStack()
        val evtType = IntStack()

        val pool = ArrayList<IElementType>()
        var tokMap = IntArray(64) { -1 }
        var compMap = IntArray(64) { -1 }

        fun tokenIdx(typeId: Int): Int {
            if (typeId < 0) return 0 // 防御：typeId 应非负
            if (typeId >= tokMap.size) tokMap = grow(tokMap, typeId)
            var idx = tokMap[typeId]
            if (idx < 0) {
                idx = pool.size
                pool.add(RemoteElementTypes.token("TYPE_$typeId"))
                tokMap[typeId] = idx
            }
            return idx
        }

        fun compIdx(typeId: Int): Int {
            if (typeId < 0) return 0
            if (typeId >= compMap.size) compMap = grow(compMap, typeId)
            var idx = compMap[typeId]
            if (idx < 0) {
                idx = pool.size
                pool.add(RemoteElementTypes.composite("TYPE_$typeId"))
                compMap[typeId] = idx
            }
            return idx
        }

        // seen 用 primitive BooleanArray（下标即节点 index）：零 boxing、零 HashSet entry，
        // 全树共享一份。既防御兄弟链成环，也避免每节点新建集合 / new NodeView。
        val seen = BooleanArray(count.toInt())

        // 显式栈迭代前序遍历（等价递归 emit，但不吃 JVM 调用栈）。
        // 栈里存"已发 START、待发 END"的复合节点；cur 为当前待访问节点。
        val stack = LongStack()
        var cur = rootIndex
        while (cur != SnapshotReader.INVALID_INDEX && cur >= 0 && cur < count || stack.isNotEmpty()) {
            if (cur == SnapshotReader.INVALID_INDEX || cur < 0 || cur >= count) {
                // 当前分支结束：弹出最近复合节点，发 END，转其下一个兄弟。
                val parent = stack.pop()
                val p = compIdx(reader.typeIdAt(parent))
                evtKind.add(K_END); evtType.add(p)
                cur = reader.nextSiblingAt(parent)
                continue
            }
            val idx = cur.toInt()
            val nextSibling = reader.nextSiblingAt(cur)
            if (seen[idx]) { cur = nextSibling; continue } // 环/重复防御
            seen[idx] = true
            if (!reader.validAt(cur)) { cur = nextSibling; continue }

            val typeId = reader.typeIdAt(cur)
            val start = reader.startUtf16At(cur)
            val end = reader.endUtf16At(cur)
            if ((reader.flagsAt(cur) and SnapshotReader.FLAG_LEAF) != 0) {
                val p = tokenIdx(typeId)
                tokType.add(p); tokStart.add(start); tokEnd.add(end)
                evtKind.add(K_ADV); evtType.add(p)
                cur = nextSibling
            } else {
                val p = compIdx(typeId)
                evtKind.add(K_START); evtType.add(p)
                stack.push(cur)
                cur = reader.firstChildAt(cur)
            }
        }
        return CompactBuildProtocol(
            reader.sourceText().toString(),
            tokType.trim(), tokStart.trim(), tokEnd.trim(),
            evtKind.trim(), evtType.trim(),
            pool.toTypedArray()
        )
    }

    /**
     * 兼容路径（对比基准用）：从 Snapshot 节点表构造旧的 BuildProtocol 对象集合。
     * 逻辑与历史版本一致，保留供 toCompact 做等价性对拍。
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
        return BuildProtocol.create(src, tokens, events)
    }

    /** 前序发射一个节点及其子树（兼容路径）。 */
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
            tokens.add(ProtocolToken(RemoteElementTypes.token(typeName), start, end))
            events.add(BuildEvent(EventKind.ADV, typeName, start, end))
            return
        }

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
