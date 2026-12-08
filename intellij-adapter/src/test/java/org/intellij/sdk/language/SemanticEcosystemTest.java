// 研究分支 research/pk-builder-native-ast：语义生态端到端测试。
// 验证 Go 事件驱动的原生 AST 上，Rename/Goto/Ref/Folding/Annotator/FindUsages
// 全部基于标准 IntelliJ PSI 契约工作 —— 零 RPC、零远程代理。
package org.intellij.sdk.language;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import org.intellij.sdk.language.semantic.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

public class SemanticEcosystemTest extends BasePlatformTestCase {

    private PsiFile file;
    private com.intellij.openapi.application.AccessToken logToken;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = PsiBuilderNativeAstTest.installNoiseFilter();
    }

    @Override protected void tearDown() throws Exception {
        GoDrivenFixture.dispose();
        file = null;
        if (logToken != null) logToken.finish();
        super.tearDown();
    }

    private void loadProtocol() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull("need -Drpsi.native.build.protocol", protoPath);
        NativeBuildProtocol protocol = NativeBuildProtocol.parse(
                new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8));
        file = GoDrivenFixture.createFile(getProject(), protocol);
        assertNotNull(file);
    }

    private List<SimplePropertyElement> properties() {
        return new ArrayList<>(PsiTreeUtil.findChildrenOfType(file, SimplePropertyElement.class));
    }

    private SimplePropertyElement prop(String name) {
        for (SimplePropertyElement p : properties()) {
            if (name.equals(p.getName())) return p;
        }
        return null;
    }

    /** 找到文本等于 name 的 VALUE 叶子节点。 */
    private PsiElement value(String name) {
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(file, PsiElement.class)) {
            if (SemanticUtil.isValue(e) && name.equals(e.getText())) return e;
        }
        return null;
    }

    /** 0. 具体 PSI 类分派 + PsiNamedElement 契约。 */
    public void testConcretePsiAndNamedElement() throws Exception {
        loadProtocol();
        List<SimplePropertyElement> props = properties();
        System.out.println("[SEM] properties=" + props.size());
        assertEquals("3 PROPERTY nodes dispatched to concrete PSI class", 3, props.size());
        for (SimplePropertyElement p : props) {
            assertTrue("PROPERTY is PsiNamedElement", p instanceof PsiNamedElement);
            assertNotNull("getName() non-null", p.getName());
            assertNotNull("getNode() real ASTNode", p.getNode());
            assertSame(p.getNode().getPsi(), p);
            System.out.println("[SEM]   prop=" + p.getName() + " class=" + p.getClass().getSimpleName());
        }
        assertNotNull("prop foo", prop("foo"));
        assertNotNull("prop bar", prop("bar"));
        assertNotNull("prop baz", prop("baz"));
    }

    /** 1. PsiReference：VALUE 解析到同名 PROPERTY 声明。 */
    public void testReferenceResolve() throws Exception {
        loadProtocol();
        PsiElement vBar = value("bar"), vFoo = value("foo"), vQux = value("qux");
        assertNotNull("VALUE bar", vBar);
        assertNotNull("VALUE foo", vFoo);
        assertNotNull("VALUE qux", vQux);
        System.out.println("[SEM-DIAG] value lang=" + vBar.getLanguage() + " id=" + vBar.getLanguage().getID()
                + " nodeType=" + vBar.getNode().getElementType()
                + " EP count=" + com.intellij.psi.PsiReferenceContributor.EP_NAME.getExtensionList().size());
        PsiReference[] refs = SemanticUtil.referencesFor(vBar);
        assertEquals("VALUE has one contributed reference", 1, refs.length);
        PsiElement rBar = refs[0].resolve();
        PsiElement rFoo = SemanticUtil.referencesFor(vFoo)[0].resolve();
        PsiElement rQux = SemanticUtil.referencesFor(vQux)[0].resolve();
        assertNotNull("bar resolves to PROPERTY bar", rBar);
        assertNotNull("foo resolves to PROPERTY foo", rFoo);
        assertNull("qux unresolved (no PROPERTY qux)", rQux);
        assertEquals("resolves to PROPERTY named bar", "bar", ((SimplePropertyElement) rBar).getName());
        assertEquals("resolves to PROPERTY named foo", "foo", ((SimplePropertyElement) rFoo).getName());
        System.out.println("[SEM] ref bar->" + ((SimplePropertyElement) rBar).getName()
                + " foo->" + ((SimplePropertyElement) rFoo).getName() + " qux->null");
    }

    /** 2. GotoDeclaration：从 VALUE 跳转到声明。 */
    public void testGotoDeclaration() throws Exception {
        loadProtocol();
        SimpleSemanticGotoHandler handler = new SimpleSemanticGotoHandler();
        PsiElement vBar = value("bar");
        assertNotNull(vBar);
        PsiElement[] targets = handler.getGotoDeclarationTargets(vBar, 0, null);
        assertEquals("goto returns one target", 1, targets.length);
        assertEquals("target is PROPERTY bar", "bar", ((SimplePropertyElement) targets[0]).getName());
        System.out.println("[SEM] goto bar -> " + ((SimplePropertyElement) targets[0]).getName());
    }

    /** 3. FindUsagesProvider：声明可查找引用。 */
    public void testFindUsages() throws Exception {
        loadProtocol();
        SimpleSemanticFindUsagesProvider provider = new SimpleSemanticFindUsagesProvider();
        SimplePropertyElement pBar = prop("bar");
        assertNotNull(pBar);
        assertTrue("can find usages for PROPERTY", provider.canFindUsagesFor(pBar));
        assertEquals("descriptive name", "bar", provider.getDescriptiveName(pBar));
        assertEquals("type", "property", provider.getType(pBar));
        assertEquals("one reference to bar", 1, SemanticUtil.findReferences(file, "bar").size());
        System.out.println("[SEM] findUsages bar -> " + SemanticUtil.findReferences(file, "bar").size());
    }

    /** 4. Annotator：未解析 VALUE 报错（经可测试的 unresolvedError 逻辑）。 */
    public void testAnnotator() throws Exception {
        loadProtocol();
        final List<String> errors = new ArrayList<>();
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(file, PsiElement.class)) {
            String err = SimpleSemanticAnnotator.unresolvedError(e);
            if (err != null) errors.add(err);
        }
        assertEquals("only qux unresolved", 1, errors.size());
        assertTrue("error mentions qux", errors.get(0).contains("qux"));
        System.out.println("[SEM] annotator errors=" + errors);
    }

    /** 5. FoldingBuilder：每个 PROPERTY 生成一个折叠描述符。 */
    public void testFoldingBuilder() throws Exception {
        loadProtocol();
        com.intellij.openapi.editor.Document doc = file.getViewProvider().getDocument();
        assertNotNull(doc);
        SimpleSemanticFoldingBuilder builder = new SimpleSemanticFoldingBuilder();
        com.intellij.lang.folding.FoldingDescriptor[] descriptors = builder.buildFoldRegions(file, doc, false);
        assertEquals("3 fold regions", 3, descriptors.length);
        String ph = builder.getPlaceholderText(descriptors[0].getElement());
        assertNotNull(ph);
        assertTrue("placeholder has = ...", ph.contains("= ..."));
        System.out.println("[SEM] folding descriptors=" + descriptors.length + " placeholder=" + ph);
    }

    /** 6. Rename：PROPERTY 改名 + 所有 VALUE 引用同步。 */
    public void testRenameWithReferences() throws Exception {
        loadProtocol();
        final SimplePropertyElement pFoo = prop("foo");
        assertNotNull(pFoo);
        final SimpleSemanticRenameProcessor processor = new SimpleSemanticRenameProcessor();
        assertTrue("can process PROPERTY", processor.canProcessElement(pFoo));
        final int[] changed = new int[1];
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait(() ->
                com.intellij.openapi.application.WriteAction.run(() ->
                        changed[0] = processor.renameWithRefs(pFoo, "alpha")));
        assertEquals("one VALUE (bar's value=foo) updated to alpha", 1, changed[0]);
        assertNull("old name gone", prop("foo"));
        assertNotNull("new name present", prop("alpha"));
        PsiElement vAlpha = value("alpha");
        assertNotNull("VALUE renamed", vAlpha);
        PsiElement resolved = SemanticUtil.referencesFor(vAlpha)[0].resolve();
        assertNotNull("VALUE alpha resolves after rename", resolved);
        assertEquals("alpha", ((SimplePropertyElement) resolved).getName());
        System.out.println("[SEM] rename foo->alpha: changed=" + changed[0]
                + " resolve->" + ((SimplePropertyElement) resolved).getName());
    }
}
