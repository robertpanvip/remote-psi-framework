// 对照基准 stub：官方 SimpleParserDefinition 的最小等价实现。
// 构建 ASTNode 树只需 createLexer/createParser/getFileNodeType/createParser/createElement，
// 不需要 createFile（PsiFile 封装）/Icons。这里逐字沿用官方的 lexer/parser/file 节点类型。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.lang.ParserDefinition;
import com.intellij.lang.PsiParser;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.project.Project;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.tree.IFileElementType;
import com.intellij.psi.tree.TokenSet;
import org.intellij.sdk.language.parser.SimpleParser;
import org.intellij.sdk.language.psi.SimpleTokenSets;
import org.intellij.sdk.language.psi.SimpleTypes;
import org.jetbrains.annotations.NotNull;

final class SimpleMinDefinition implements ParserDefinition {
    static final IFileElementType FILE = new IFileElementType(SimpleLanguage.INSTANCE);

    @NotNull @Override public Lexer createLexer(Project project) {
        return new SimpleLexerAdapter();
    }
    @NotNull @Override public TokenSet getCommentTokens() {
        return SimpleTokenSets.COMMENTS;
    }
    @NotNull @Override public TokenSet getStringLiteralElements() {
        return TokenSet.EMPTY;
    }
    @NotNull @Override public PsiParser createParser(Project project) {
        return new SimpleParser();
    }
    @NotNull @Override public IFileElementType getFileNodeType() {
        return FILE;
    }
    @NotNull @Override public PsiFile createFile(@NotNull FileViewProvider viewProvider) {
        throw new UnsupportedOperationException("not needed for ASTNode dump");
    }
    @NotNull @Override public PsiElement createElement(ASTNode node) {
        // ASTNode dump 不需要 PSI 封装；返回一个通用 wrapper 占位即可。
        return new com.intellij.extapi.psi.ASTWrapperPsiElement(node);
    }
}
