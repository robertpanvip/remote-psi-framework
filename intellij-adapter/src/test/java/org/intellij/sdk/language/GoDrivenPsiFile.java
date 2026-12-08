// 研究分支 PoC（完整 PSI 流程 + 语义生态）：测试 FileType、ParserDefinition 与 PsiFile。
//
// 目的：让 PsiFileFactory 走 IntelliJ 标准的文件创建流程，但 lexer/parser
// 由 Go 事件驱动，createElement 分派具体 PSI 类 —— 验证「IDE 原生拥有最终 AST/PSI」
// 且 Rename/Goto/Ref/Folding/Annotator 等语义能力可在原生树上工作。
//
// 关键（2026-12-09 语义生态阶段）：
//   - 所有 elementType(SimpleTypes.*) 归属 SimpleLanguage；ASTNode.getPsi() 按
//     elementType language 查 ParserDefinition.createElement。
//   - 因此 file 语言、FileType 语言、ParserDefinition 注册 key 三者统一为 SimpleLanguage：
//     PsiFileFactory 由 FileType 找到 SimpleLanguage 的 ParserDefinition（本 PoC 注册的
//     GoDrivenParserDefinition），从而整棵树的 getPsi()/PsiTreeUtil/语义扩展点全部命中。
//   - SimpleMinDefinition 从未注册到 EP，仅测试内 new 出来直接构建裸 AST，故不冲突。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.lang.ParserDefinition;
import com.intellij.lang.PsiParser;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.fileTypes.LanguageFileType;
import com.intellij.openapi.project.Project;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.extapi.psi.PsiFileBase;
import com.intellij.psi.tree.IFileElementType;
import com.intellij.psi.tree.TokenSet;
import org.intellij.sdk.language.semantic.SimplePsiFactory;
import org.jetbrains.annotations.NotNull;

/** Go 驱动的 FileType，绑定 SimpleLanguage —— 让 PsiFileFactory 命中我们的 ParserDefinition。 */
final class GoDrivenFileType extends LanguageFileType {
    static final GoDrivenFileType INSTANCE = new GoDrivenFileType();
    private GoDrivenFileType() { super(SimpleLanguage.INSTANCE); }
    @NotNull @Override public String getName() { return "GoDrivenSimple"; }
    @NotNull @Override public String getDescription() { return "Go-driven Simple PSI semantic PoC"; }
    @NotNull @Override public String getDefaultExtension() { return "gd"; }
    @Override public javax.swing.Icon getIcon() { return null; }
}

final class GoDrivenContext {
    static final ThreadLocal<NativeBuildProtocol> CURRENT = new ThreadLocal<>();
}

/** Go 事件驱动的 ParserDefinition，注册到 SimpleLanguage。 */
final class GoDrivenParserDefinition implements ParserDefinition {
    static final IFileElementType FILE = new IFileElementType(SimpleLanguage.INSTANCE);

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
        return SimplePsiFactory.createElement(node);
    }

    @NotNull @Override public TokenSet getCommentTokens() {
        return org.intellij.sdk.language.psi.SimpleTokenSets.COMMENTS;
    }
    @NotNull @Override public TokenSet getStringLiteralElements() { return TokenSet.EMPTY; }
    @NotNull @Override public SpaceRequirements spaceExistanceTypeBetweenTokens(ASTNode l, ASTNode r) {
        return SpaceRequirements.MAY;
    }
}

/** Go 驱动的 PsiFile，语言为 SimpleLanguage。 */
final class GoDrivenPsiFile extends PsiFileBase {
    GoDrivenPsiFile(@NotNull FileViewProvider viewProvider) {
        super(viewProvider, SimpleLanguage.INSTANCE);
    }

    @NotNull @Override public com.intellij.openapi.fileTypes.FileType getFileType() {
        return GoDrivenFileType.INSTANCE;
    }
}
