// 通用 Lexer：消费 Go 协议的 TOK 流。
//
// 与 test 版 RemoteTokenLexer 等价，但用通用 ProtocolToken（elementType 由名字动态解析），
// 不依赖任何具体语言类型。PsiBuilderFactoryImpl 接受任意 Lexer 实现，因此 Kotlin 侧
// 完全不执行词法逻辑——token 由 Go/Rust 语言服务提供。
package dev.remotepsi.nativeast

import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerPosition
import com.intellij.psi.tree.IElementType
import org.jetbrains.annotations.NotNull

class ProtocolTokenLexer(
    @JvmField val protocolTokens: List<ProtocolToken>
) : Lexer() {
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

    override fun getTokenType(): IElementType? =
        protocolTokens.getOrNull(index)?.type

    override fun getTokenStart(): Int =
        protocolTokens.getOrNull(index)?.start ?: eofOffset()

    override fun getTokenEnd(): Int =
        protocolTokens.getOrNull(index)?.end ?: eofOffset()

    override fun advance() { index++ }

    override fun getCurrentPosition(): LexerPosition {
        // 与 getTokenStart 同源：EOF 时用 buffer.length 而非 0，避免 restore 误回到开头。
        val off = protocolTokens.getOrNull(index)?.start ?: eofOffset()
        return object : LexerPosition {
            override fun getOffset(): Int = off
            override fun getState(): Int = 0
        }
    }

    override fun restore(@NotNull position: LexerPosition) {
        if (protocolTokens.isEmpty()) { index = 0; return }
        // 按 offset 对齐 token 起点；重复偏移取第一个，EOF 偏移（buffer.length）落空则置于末尾。
        val found = protocolTokens.indexOfFirst { it.start == position.offset }
        index = if (found >= 0) found else protocolTokens.size
    }

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = buffer.length
}
