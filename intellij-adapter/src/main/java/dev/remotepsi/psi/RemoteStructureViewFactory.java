package dev.remotepsi.psi;

import com.intellij.ide.structureView.StructureViewBuilder;
import com.intellij.ide.structureView.StructureViewModel;
import com.intellij.ide.structureView.StructureViewModelBase;
import com.intellij.ide.structureView.StructureViewTreeElement;
import com.intellij.ide.structureView.TreeBasedStructureViewBuilder;
import com.intellij.ide.util.treeView.smartTree.TreeElement;
import com.intellij.lang.PsiStructureViewFactory;
import com.intellij.navigation.ItemPresentation;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.Icon;

/**
 * 结构视图 EP（硬切后操作原生 PSI 树），零 RPC。
 *
 * <p>只把"命名节点"（FUNCTION/PARAM/IDENTIFIER）呈现为结构树元素，
 * 类型经 {@link RemotePsiContext#typeIdOf} 从 TYPE_&lt;id&gt; elementType 读取，
 * 不再依赖影子 PSI 的 PsiNamedElement / RemotePsiFile。
 */
public final class RemoteStructureViewFactory implements PsiStructureViewFactory {
    @Override
    public @Nullable StructureViewBuilder getStructureViewBuilder(@NotNull PsiFile psiFile) {
        if (RemotePsiContext.ofFile(psiFile) == null) return null;
        return new TreeBasedStructureViewBuilder() {
            @Override
            public @NotNull StructureViewModel createStructureViewModel(@Nullable Editor editor) {
                return new StructureViewModelBase(psiFile, editor,
                        new NativeStructureElement(psiFile)) {
                    @Override
                    public boolean isSuitable(PsiElement element) {
                        return element instanceof PsiFile || isNamed(element);
                    }
                };
            }
        };
    }

    /** 命名节点判定：FUNCTION/PARAM/IDENTIFIER 且有非空文本。 */
    private static boolean isNamed(PsiElement e) {
        if (RemotePsiContext.of(e) == null) return false;
        int t = RemotePsiContext.typeIdOf(e);
        boolean named = t == RemoteTypeIds.TYPE_FUNCTION
                || t == RemoteTypeIds.TYPE_PARAM
                || t == RemoteTypeIds.TYPE_IDENTIFIER;
        return named && e.getText() != null && !e.getText().trim().isEmpty();
    }

    /** 结构树元素：包裹一个原生 PSI 节点，递归暴露命名子节点。 */
    static final class NativeStructureElement implements StructureViewTreeElement {
        private final PsiElement element;

        NativeStructureElement(PsiElement element) { this.element = element; }

        @Override public Object getValue() { return element; }

        @Override
        public void navigate(boolean requestFocus) {
            if (element instanceof com.intellij.pom.Navigatable) {
                ((com.intellij.pom.Navigatable) element).navigate(requestFocus);
            }
        }

        @Override public boolean canNavigate() { return true; }
        @Override public boolean canNavigateToSource() { return true; }

        @Override
        public @NotNull ItemPresentation getPresentation() {
            return new ItemPresentation() {
                @Override public String getPresentableText() {
                    if (element instanceof PsiFile) return ((PsiFile) element).getName();
                    String text = element.getText();
                    return text == null ? "" : text.trim();
                }
                @Override public String getLocationString() { return null; }
                @Override public @Nullable Icon getIcon(boolean unused) { return null; }
            };
        }

        @Override
        public @NotNull TreeElement[] getChildren() {
            java.util.List<PsiElement> named = collectNamedChildren(element);
            TreeElement[] out = new TreeElement[named.size()];
            for (int i = 0; i < named.size(); i++) out[i] = new NativeStructureElement(named.get(i));
            return out;
        }

        /** 深度优先收集直接命名后代（跳过匿名包装节点）。 */
        private static java.util.List<PsiElement> collectNamedChildren(PsiElement parent) {
            java.util.List<PsiElement> out = new java.util.ArrayList<>();
            for (PsiElement c : parent.getChildren()) {
                if (isNamed(c)) {
                    out.add(c);
                } else {
                    out.addAll(collectNamedChildren(c));
                }
            }
            return out;
        }
    }
}
