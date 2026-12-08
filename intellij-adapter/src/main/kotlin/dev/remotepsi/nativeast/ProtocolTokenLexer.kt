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

    override fun getTokenType(): IElementType? =
        if (index in protocolTokens.indices) protocolTokens[index].type else null

    override fun getTokenStart(): Int = protocolTokens[index].start

    override fun getTokenEnd(): Int = protocolTokens[index].end

    override fun advance() { index++ }

    override fun getCurrentPosition(): LexerPosition {
        val off = if (index in protocolTokens.indices) protocolTokens[index].start else 0
        return object : LexerPosition {
            override fun getOffset(): Int = off
            override fun getState(): Int = 0
        }
    }

    override fun restore(@NotNull position: LexerPosition) {
        index = protocolTokens.indexOfFirst { it.start == position.offset }
            .let { if (it >= 0) it else protocolTokens.size }
    }

    override fun getBufferSequence(): CharSequence = buffer

    override fun getBufferEnd(): Int = buffer.length
}
