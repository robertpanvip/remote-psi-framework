// 研究分支 research/pk-builder-native-ast：共享测试夹具。
// 集中管理「注册 Go 驱动 ParserDefinition + PsiReferenceContributor + 创建 PsiFile + 清理」，
// 供原生 AST 测试与语义生态测试复用，避免扩展点注册散落。
package org.intellij.sdk.language;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiFile;
import com.intellij.util.KeyedLazyInstance;
import org.intellij.sdk.language.semantic.SimpleReferenceContributor;

public final class GoDrivenFixture {
    private static GoDrivenParserDefinition registered;
    private static com.intellij.psi.impl.source.resolve.reference.PsiReferenceContributorEP contributorBean;
    private static Disposable disposable;

    private GoDrivenFixture() {}

    /** 注册 Go 驱动的 ParserDefinition + ReferenceContributor，并由 Go 协议创建 PsiFile。 */
    public static PsiFile createFile(Project project, NativeBuildProtocol protocol) {
        dispose();
        disposable = new Disposable() {
            @Override public void dispose() {}
        };
        registered = new GoDrivenParserDefinition();
        com.intellij.lang.LanguageParserDefinitions.INSTANCE.addExplicitExtension(
                SimpleLanguage.INSTANCE, registered);
        contributorBean = new com.intellij.psi.impl.source.resolve.reference.PsiReferenceContributorEP();
        contributorBean.language = "Simple";
        contributorBean.implementationClass = SimpleReferenceContributor.class.getName();
        com.intellij.psi.PsiReferenceContributor.EP_NAME.getPoint().registerExtension(contributorBean, disposable);
        // FileTypeManager.associateExtension 会触发 fileTypesChanged 事件，需写动作。
        ApplicationManager.getApplication().invokeAndWait(() ->
                com.intellij.openapi.application.WriteAction.run(() ->
                        com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                                .associateExtension(GoDrivenFileType.INSTANCE, "gd")));
        GoDrivenContext.CURRENT.set(protocol);
        return com.intellij.psi.PsiFileFactory.getInstance(project)
                .createFileFromText("poc.gd", GoDrivenFileType.INSTANCE, protocol.src);
    }

    /** 恢复扩展点注册与 ThreadLocal。 */
    public static void dispose() {
        GoDrivenContext.CURRENT.remove();
        if (registered != null) {
            com.intellij.lang.LanguageParserDefinitions.INSTANCE.removeExplicitExtension(
                    SimpleLanguage.INSTANCE, registered);
            registered = null;
        }
        if (contributorBean != null) {
            com.intellij.psi.PsiReferenceContributor.EP_NAME.getPoint().unregisterExtension(contributorBean);
            contributorBean = null;
        }
        if (disposable != null) {
            disposable.dispose();
            disposable = null;
        }
        ApplicationManager.getApplication().invokeAndWait(() ->
                com.intellij.openapi.application.WriteAction.run(() ->
                        com.intellij.openapi.fileTypes.FileTypeManager.getInstance()
                                .removeAssociatedExtension(GoDrivenFileType.INSTANCE, "gd")));
    }
}
