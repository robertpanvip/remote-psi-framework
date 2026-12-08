package dev.remotepsi.psi

import com.intellij.psi.tree.IElementType

/**
 * 远程 PSI 的词法 token 类型（方案 A：本地词法扫描，零 RPC）。
 *
 * 这些 token 从 Snapshot 的 sourceText 现场词法扫描得到，不依赖节点表。
 * IElementType 绑定 RemoteLanguage 单例，避免重复注册语言。
 */
object RemoteTokenTypes {
    private val LANG: RemoteLanguage = RemoteLanguage.getInstance("RemotePSI", "remote-engine")

    @JvmField val KEYWORD: IElementType = IElementType("RPSI_KEYWORD", LANG)
    @JvmField val IDENTIFIER: IElementType = IElementType("RPSI_IDENTIFIER", LANG)
    @JvmField val NUMBER: IElementType = IElementType("RPSI_NUMBER", LANG)
    @JvmField val BRACE: IElementType = IElementType("RPSI_BRACE", LANG)
    @JvmField val PAREN: IElementType = IElementType("RPSI_PAREN", LANG)
    @JvmField val BRACKET: IElementType = IElementType("RPSI_BRACKET", LANG)
    @JvmField val COMMA: IElementType = IElementType("RPSI_COMMA", LANG)
    @JvmField val SEMICOLON: IElementType = IElementType("RPSI_SEMICOLON", LANG)
    @JvmField val OPERATION: IElementType = IElementType("RPSI_OPERATION", LANG)
    @JvmField val WHITESPACE: IElementType = IElementType("RPSI_WHITESPACE", LANG)
    @JvmField val BAD_CHARACTER: IElementType = IElementType("RPSI_BAD_CHARACTER", LANG)
}
