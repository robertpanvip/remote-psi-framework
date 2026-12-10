// 通用事件驱动 PsiParser：把 Go 的语法事件翻译成 PsiBuilder 的 mark/advanceLexer/done。
//
// 数据源抽象为 EventSource：文本协议走 ListEventSource（名字比较），生产 Snapshot
// 走 CompactEventSource（池对象身份比较，零字符串分配）。两条路径共用回放逻辑。
//
// Go emitbuild 已保证：WHITE_SPACE/COMMENT 不显式 ADV（由 PsiBuilder 自动跳过），
// 零长度 ERROR_ELEMENT 输出 START/END（空复合节点）。Kotlin 侧只机械回放。
package dev.remotepsi.nativeast

import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.psi.tree.IElementType
import java.util.ArrayDeque

class EventDrivenPsiParser(private val source: EventSource) : PsiParser {
    /** 文本协议兼容构造器（调试/测试路径）。 */
    constructor(events: List<BuildEvent>) : this(ListEventSource(events))

    /** token 名字比对失配数（供对拍/诊断；0 表示 Go token 流与 Lexer 完全对齐）。 */
    @Volatile
    var mismatchCount: Int = 0
        private set

    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val stack = ArrayDeque<PsiBuilder.Marker>()
        mismatchCount = 0
        val n = source.size
        for (i in 0 until n) {
            when (source.kindAt(i)) {
                EventKind.START -> stack.push(builder.mark())
                EventKind.ADV -> {
                    val actual = builder.tokenType
                    val expected = source.elementTypeAt(i)
                    val aligned = actual != null && if (expected != null) {
                        // 紧凑路径：Lexer 与 Parser 共用同一 elementType 池，对象身份比较零分配。
                        actual === expected
                    } else {
                        // 文本路径：按名字末段比较（兼容 Go emitbuild 的 typeName）。
                        norm(actual) == norm(source.typeNameAt(i))
                    }
                    if (!aligned) mismatchCount++
                    builder.advanceLexer()
                }
                EventKind.END -> {
                    val m = stack.pop()
                    val expected = source.elementTypeAt(i)
                    m.done(expected ?: RemoteElementTypes.composite(source.typeNameAt(i)))
                }
            }
        }
        require(stack.isEmpty()) { "unclosed markers: ${stack.size}" }
        return builder.treeBuilt
    }

    companion object {
        /** 取 IElementType 名字末段（去掉包名前缀），与 Go 事件 typeName 对齐。 */
        @JvmStatic
        fun norm(t: IElementType): String = norm(t.toString())

        /** 对字符串形式的 elementType 取末段。 */
        @JvmStatic
        fun norm(s: String): String {
            var name = s
            val dot = name.lastIndexOf('.')
            if (dot >= 0) name = name.substring(dot + 1)
            // IDEA 的 FILE 节点 toString 可能是 "SIMPLE_FILE" 或含 "file"，统一成协议名。
            if (name == "FILE" || name.contains("file", ignoreCase = true)) name = "SIMPLE_FILE"
            return name
        }
    }
}
