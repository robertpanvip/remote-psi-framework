// 紧凑构建协议：Snapshot 节点表直接物化为 primitive 数组，零中间对象。
//
// 对比 BuildProtocol（ArrayList<ProtocolToken> + ArrayList<BuildEvent>）：
//   - 不再为每叶子分配 ProtocolToken 对象、每事件分配 BuildEvent 对象；
//   - 不再为每节点拼接 "TYPE_<id>" 字符串（typeId → IElementType 池化，只拼一次）；
//   - ADV 一致性校验从 IElementType.toString() 名字比较升级为对象身份比较（更快更准）。
//
// 设计取舍（评审 P0 方案修正）：评审建议的「单向事件游标」与 Lexer.restore() 的
// 随机访问契约冲突——Lexer 必须能按 offset 回退定位。因此这里用紧凑 primitive
// 数组（IntArray/ByteArray）而非单向游标：既消除对象分配，又保留随机访问。
package dev.remotepsi.nativeast

import com.intellij.psi.tree.IElementType

/**
 * 紧凑构建协议。所有字段为 primitive 数组，元素类型经 [typePool] 间接引用。
 *
 * [tokenTypeIdx]/[eventTypeIdx] 是 [typePool] 的下标，而非 Snapshot 的 typeId——
 * 这样 Lexer/Parser 热路径只需一次数组访问，无 boxing、无字符串拼接。
 */
class CompactBuildProtocol(
    @JvmField val src: String,
    @JvmField val tokenTypeIdx: IntArray,
    @JvmField val tokenStarts: IntArray,
    @JvmField val tokenEnds: IntArray,
    @JvmField val eventKinds: ByteArray,
    @JvmField val eventTypeIdx: IntArray,
    @JvmField val typePool: Array<IElementType>
) {
    @JvmField val tokenCount: Int = tokenStarts.size
    @JvmField val eventCount: Int = eventKinds.size

    init {
        require(tokenTypeIdx.size == tokenCount && tokenEnds.size == tokenCount) {
            "token arrays length mismatch"
        }
        require(eventTypeIdx.size == eventCount) { "event arrays length mismatch" }
    }

    fun tokenType(i: Int): IElementType = typePool[tokenTypeIdx[i]]
    fun eventType(i: Int): IElementType = typePool[eventTypeIdx[i]]
    fun eventKind(i: Int): EventKind = KINDS[eventKinds[i].toInt()]

    companion object {
        /** EventKind.values() 每次调用会 clone 数组——缓存一次，热路径零分配。 */
        private val KINDS = EventKind.values()
    }
}

/** 紧凑 token 数据源（生产路径 → Lexer）。 */
class CompactTokenSource(private val c: CompactBuildProtocol) : TokenSource {
    override val size: Int get() = c.tokenCount
    override fun typeAt(i: Int): IElementType = c.tokenType(i)
    override fun startAt(i: Int): Int = c.tokenStarts[i]
    override fun endAt(i: Int): Int = c.tokenEnds[i]
}

/** 紧凑事件数据源（生产路径 → Parser）。 */
class CompactEventSource(private val c: CompactBuildProtocol) : EventSource {
    override val size: Int get() = c.eventCount
    override fun kindAt(i: Int): EventKind = c.eventKind(i)
    override fun typeNameAt(i: Int): String = c.eventType(i).toString()
    override fun elementTypeAt(i: Int): IElementType = c.eventType(i)
}
