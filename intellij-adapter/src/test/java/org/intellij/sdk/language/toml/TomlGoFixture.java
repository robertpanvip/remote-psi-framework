// 研究分支 research/pk-builder-native-ast：TOML Go 驱动夹具。
// 注册一个「lexer/parser 由 Go 事件驱动、其余委托官方 TomlParserDefinition」的定义，
// 从而让构建出的原生 AST 使用官方具体 PSI 类（TomlKeyValue/TomlTable/...），
// 复用官方插件的 PSI 语义生态。
package org.intellij.sdk.language.toml;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.lang.ASTNode;
import com.intellij.lang.Language;
import com.intellij.lang.ParserDefinition;
import com.intellij.lang.PsiParser;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.project.Project;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.tree.IFileElementType;
import com.intellij.psi.tree.TokenSet;
import org.jetbrains.annotations.NotNull;

import java.lang.reflect.Constructor;

public final class TomlGoFixture {
    private static ClassLoader cl;
    private static ParserDefinition official;
    private static GoTomlDefinition goDef;
    private static TomlBuildProtocol current;

    private TomlGoFixture() {}

    private static ClassLoader loader() {
        if (cl == null) {
            cl = PluginManagerCore.getPlugin(PluginId.getId("org.toml.lang")).getPluginClassLoader();
            if (cl == null) throw new IllegalStateException("toml plugin classloader unavailable");
        }
        return cl;
    }

    private static ParserDefinition official() {
        if (official == null) {
            try {
                Class<?> c = loader().loadClass("org.toml.lang.parse.TomlParserDefinition");
                Constructor<?> ctor = c.getDeclaredConstructor();
                ctor.setAccessible(true);
                official = (ParserDefinition) ctor.newInstance();
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
        return official;
    }

    static Language language() {
        try {
            return (Language) loader().loadClass("org.toml.lang.TomlLanguage")
                    .getField("INSTANCE").get(null);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    static FileType fileType() {
        try {
            return (FileType) loader().loadClass("org.toml.lang.psi.TomlFileType")
                    .getField("INSTANCE").get(null);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    /** lexer/parser 走 Go 事件，其余委托官方定义。 */
    static final class GoTomlDefinition implements ParserDefinition {
        @NotNull @Override public Lexer createLexer(Project project) {
            return new TomlRemoteLexer(current.tokens);
        }
        @NotNull @Override public PsiParser createParser(Project project) {
            return new TomlEventParser(current.events);
        }
        @NotNull @Override public IFileElementType getFileNodeType() { return official().getFileNodeType(); }
        @NotNull @Override public PsiFile createFile(@NotNull FileViewProvider vp) { return official().createFile(vp); }
        @NotNull @Override public PsiElement createElement(@NotNull ASTNode node) { return official().createElement(node); }
        @NotNull @Override public TokenSet getCommentTokens() { return official().getCommentTokens(); }
        @NotNull @Override public TokenSet getStringLiteralElements() { return official().getStringLiteralElements(); }
        @NotNull @Override public SpaceRequirements spaceExistanceTypeBetweenTokens(ASTNode l, ASTNode r) {
            return official().spaceExistanceTypeBetweenTokens(l, r);
        }
    }

    /** 注册 Go 定义覆盖官方，并由 Go 协议创建 TOML PsiFile。 */
    public static PsiFile createFile(Project project, TomlBuildProtocol protocol) {
        dispose();
        current = protocol;
        goDef = new GoTomlDefinition();
        com.intellij.lang.LanguageParserDefinitions.INSTANCE.addExplicitExtension(language(), goDef);
        return com.intellij.psi.PsiFileFactory.getInstance(project)
                .createFileFromText("poc.toml", fileType(), protocol.src);
    }

    public static void dispose() {
        current = null;
        if (goDef != null) {
            com.intellij.lang.LanguageParserDefinitions.INSTANCE.removeExplicitExtension(language(), goDef);
            goDef = null;
        }
    }
}
