// 构建数据源抽象（低分配建树）。
//
// PsiBuilder 链路（Lexer + Parser）只依赖本文件的接口，不关心数据来自：
//   - 文本协议的对象集合（BuildProtocol：调试/测试路径，节点少）；
//   - Snapshot 直接物化的紧凑 primitive 数组（CompactBuildProtocol：生产路径）。
// 两条路径共用同一套 mark/advanceLexer/done 回放逻辑，避免维护两套 Parser。
package dev.remotepsi.nativeast

import com.intellij.psi.tree.IElementType

/** 叶子 token 数据源（Lexer 消费）。实现必须支持按 index 随机访问（Lexer.restore 契约）。 */
interface TokenSource {
    val size: Int
    fun typeAt(i: Int): IElementType
    fun startAt(i: Int): Int
    fun endAt(i: Int): Int
}

/** 语法事件数据源（Parser 消费）。 */
interface EventSource {
    val size: Int
    fun kindAt(i: Int): EventKind

    /** 事件携带的类型名（文本路径用于 mismatch 诊断；紧凑路径不调用）。 */
    fun typeNameAt(i: Int): String

    /** 预解析的元素类型。紧凑路径返回池实例→对象身份比较；文本路径返回 null→走名字比较。 */
    fun elementTypeAt(i: Int): IElementType? = null
}

/** 文本协议（BuildProtocol）的 token 适配器。 */
class ListTokenSource(private val tokens: List<ProtocolToken>) : TokenSource {
    override val size: Int get() = tokens.size
    override fun typeAt(i: Int): IElementType = tokens[i].type
    override fun startAt(i: Int): Int = tokens[i].start
    override fun endAt(i: Int): Int = tokens[i].end
}

/** 文本协议（BuildProtocol）的事件适配器。 */
class ListEventSource(private val events: List<BuildEvent>) : EventSource {
    override val size: Int get() = events.size
    override fun kindAt(i: Int): EventKind = events[i].kind
    override fun typeNameAt(i: Int): String = events[i].typeName
}
