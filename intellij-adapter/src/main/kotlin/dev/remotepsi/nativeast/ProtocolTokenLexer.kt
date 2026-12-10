// 通用 Lexer：消费 Go 协议的 TOK 流（PsiBuilderFactoryImpl 接受任意 Lexer）。
//
// 数据源抽象为 TokenSource：文本协议走 ListTokenSource，生产 Snapshot 走
// CompactTokenSource。Kotlin 侧完全不执行词法逻辑——token 由 Go/Rust 语言服务提供。
package dev.remotepsi.nativeast

import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerPosition
import com.intellij.psi.tree.IElementType
import org.jetbrains.annotations.NotNull

class ProtocolTokenLexer(private val source: TokenSource) : Lexer() {
    /** 文本协议兼容构造器（调试/测试路径）。 */
    constructor(tokens: List<ProtocolToken>) : this(ListTokenSource(tokens))

    private var buffer: CharSequence = ""
    private var index = -1

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        this.index = -1
        advance()
    }

    override fun getState(): Int = 0

    /** EOF 的规范位置：缓冲区末尾。空 token 流与消费完后都归一到此值。 */
    private fun eofOffset(): Int = buffer.length

    /** 当前是否在有效 token 上（index=-1 未 start、index=size EOF 都归一到 EOF）。 */
    private fun inBounds(): Boolean = index >= 0 && index < source.size

    override fun getTokenType(): IElementType? =
        if (inBounds()) source.typeAt(index) else null

    override fun getTokenStart(): Int =
        if (inBounds()) source.startAt(index) else eofOffset()

    override fun getTokenEnd(): Int =
        if (inBounds()) source.endAt(index) else eofOffset()

    override fun advance() { index++ }

    override fun getCurrentPosition(): LexerPosition {
        // 与 getTokenStart 同源：EOF 时用 buffer.length 而非 0，避免 restore 误回到开头。
        val off = if (inBounds()) source.startAt(index) else eofOffset()
        return object : LexerPosition {
            override fun getOffset(): Int = off
            override fun getState(): Int = 0
        }
    }

    override fun restore(@NotNull position: LexerPosition) {
        val n = source.size
        if (n == 0) { index = 0; return }
        // 按 offset 对齐 token 起点；重复偏移取第一个，EOF 偏移（buffer.length）落空则置于末尾。
        var found = -1
        for (i in 0 until n) {
            if (source.startAt(i) == position.offset) { found = i; break }
        }
        index = if (found >= 0) found else n
    }

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = buffer.length
}
