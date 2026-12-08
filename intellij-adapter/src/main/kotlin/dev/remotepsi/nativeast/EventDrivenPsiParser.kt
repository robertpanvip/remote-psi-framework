// 通用事件驱动 PsiParser：把 Go 的语法事件翻译成 PsiBuilder 的 mark/advanceLexer/done。
//
// 与 test 版 EventDrivenPsiParser 等价，但：
//   - 不硬编码 SimpleTypes（复合节点类型由 RemoteElementTypes 按事件 typeName 解析）；
//   - token 一致性校验用「事件 typeName」与「Lexer 当前 elementType 的名字」对比，
//     通过 IElementType.toString() 的末段名字比较，零语言语义。
//
// Go emitbuild 已保证：WHITE_SPACE/COMMENT 不显式 ADV（由 PsiBuilder 自动跳过），
// 零长度 ERROR_ELEMENT 输出 START/END（空复合节点）。Kotlin 侧只机械回放。
package dev.remotepsi.nativeast

import com.intellij.lang.ASTNode
import com.intellij.lang.PsiBuilder
import com.intellij.lang.PsiParser
import com.intellij.psi.tree.IElementType
import java.util.ArrayDeque

class EventDrivenPsiParser(
    @JvmField val events: List<BuildEvent>
) : PsiParser {

    /** token 名字比对失配数（供对拍/诊断；0 表示 Go token 流与 Lexer 完全对齐）。 */
    @Volatile
    var mismatchCount: Int = 0
        private set

    override fun parse(root: IElementType, builder: PsiBuilder): ASTNode {
        val stack = ArrayDeque<PsiBuilder.Marker>()
        mismatchCount = 0
        for (e in events) {
            when (e.kind) {
                EventKind.START -> stack.push(builder.mark())
                EventKind.ADV -> {
                    val actual = builder.tokenType
                    if (actual == null || norm(actual) != norm(e.typeName)) {
                        mismatchCount++
                    }
                    builder.advanceLexer()
                }
                EventKind.END -> {
                    val m = stack.pop()
                    m.done(RemoteElementTypes.composite(e.typeName))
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
