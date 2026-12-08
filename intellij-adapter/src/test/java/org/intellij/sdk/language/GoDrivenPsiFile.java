// 研究分支 PoC（完整 PSI 流程专用）：测试语言、ParserDefinition 与 PsiFile。
//
// 目的：让 PsiFileFactory 走 IntelliJ 标准的文件创建流程，但 lexer/parser
// 由 Go 事件驱动 —— 验证「IDE 原生拥有最终 AST/PSI」这条路线在完整流程下
// 是否成立（getNode()/getPsi() 双向链接、PsiTreeUtil 能否遍历到子节点）。
package org.intellij.sdk.language;

import com.intellij.extapi.psi.ASTWrapperPsiElement;
import com.intellij.lang.ASTNode;
import com.intellij.lang.Language;
import com.intellij.lang.ParserDefinition;
import com.intellij.lang.PsiParser;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.project.Project;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.extapi.psi.PsiFileBase;
import com.intellij.psi.tree.IFileElementType;
import com.intellij.psi.tree.TokenSet;
import org.jetbrains.annotations.NotNull;

final class GoDrivenLanguage extends Language {
    static final GoDrivenLanguage INSTANCE = new GoDrivenLanguage();
    private GoDrivenLanguage() { super("GoDrivenSimple"); }
}

final class GoDrivenFileType extends com.intellij.openapi.fileTypes.LanguageFileType {
    static final GoDrivenFileType INSTANCE = new GoDrivenFileType();
    private GoDrivenFileType() { super(GoDrivenLanguage.INSTANCE); }
    @NotNull @Override public String getName() { return "GoDriven"; }
    @NotNull @Override public String getDescription() { return "Go-driven PSI PoC"; }
    @NotNull @Override public String getDefaultExtension() { return "gd"; }
    @Override public javax.swing.Icon getIcon() { return null; }
}

final class GoDrivenContext {
    static final ThreadLocal<NativeBuildProtocol> CURRENT = new ThreadLocal<>();
}

final class GoDrivenParserDefinition implements ParserDefinition {
    static final IFileElementType FILE = new IFileElementType(GoDrivenLanguage.INSTANCE);

    @NotNull @Override public Lexer createLexer(Project project) {
        NativeBuildProtocol p = GoDrivenContext.CURRENT.get();
        if (p == null) throw new IllegalStateException("no Go protocol in context");
        return new RemoteTokenLexer(p.tokens);
    }

    @NotNull @Override public PsiParser createParser(Project project) {
        NativeBuildProtocol p = GoDrivenContext.CURRENT.get();
        if (p == null) throw new IllegalStateException("no Go protocol in context");
        return new EventDrivenPsiParser(p.events);
    }

    @NotNull @Override public IFileElementType getFileNodeType() { return FILE; }

    @NotNull @Override public PsiFile createFile(@NotNull FileViewProvider viewProvider) {
        return new GoDrivenPsiFile(viewProvider);
    }

    @NotNull @Override public PsiElement createElement(ASTNode node) {
        return new ASTWrapperPsiElement(node);
    }

    @NotNull @Override public TokenSet getCommentTokens() { return TokenSet.EMPTY; }
    @NotNull @Override public TokenSet getStringLiteralElements() { return TokenSet.EMPTY; }
    @NotNull @Override public SpaceRequirements spaceExistanceTypeBetweenTokens(ASTNode l, ASTNode r) {
        return SpaceRequirements.MAY;
    }
}

final class GoDrivenPsiFile extends PsiFileBase {
    GoDrivenPsiFile(@NotNull FileViewProvider viewProvider) {
        super(viewProvider, GoDrivenLanguage.INSTANCE);
    }

    @NotNull @Override public com.intellij.openapi.fileTypes.FileType getFileType() {
        return com.intellij.openapi.fileTypes.FileTypes.PLAIN_TEXT;
    }
}
