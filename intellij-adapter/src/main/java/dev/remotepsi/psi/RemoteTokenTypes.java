package dev.remotepsi.psi;

import com.intellij.psi.tree.IElementType;

/**
 * 远程 PSI 的词法 token 类型（方案 A：本地词法扫描，零 RPC）。
 *
 * <p>注意：这些 token 是从 Snapshot 的 sourceText 现场词法扫描得到的，
 * 不依赖节点表（toy 快照的节点表不含标点 token）。IElementType 绑定
 * {@link RemoteLanguage} 单例，避免重复注册语言。
 */
public final class RemoteTokenTypes {
    private RemoteTokenTypes() {}

    private static final RemoteLanguage LANG = RemoteLanguage.getInstance("RemotePSI", "remote-engine");

    public static final IElementType KEYWORD = new IElementType("RPSI_KEYWORD", LANG);
    public static final IElementType IDENTIFIER = new IElementType("RPSI_IDENTIFIER", LANG);
    public static final IElementType NUMBER = new IElementType("RPSI_NUMBER", LANG);
    public static final IElementType BRACE = new IElementType("RPSI_BRACE", LANG);
    public static final IElementType PAREN = new IElementType("RPSI_PAREN", LANG);
    public static final IElementType BRACKET = new IElementType("RPSI_BRACKET", LANG);
    public static final IElementType COMMA = new IElementType("RPSI_COMMA", LANG);
    public static final IElementType SEMICOLON = new IElementType("RPSI_SEMICOLON", LANG);
    public static final IElementType OPERATION = new IElementType("RPSI_OPERATION", LANG);
    public static final IElementType WHITESPACE = new IElementType("RPSI_WHITESPACE", LANG);
    public static final IElementType BAD_CHARACTER = new IElementType("RPSI_BAD_CHARACTER", LANG);
}
