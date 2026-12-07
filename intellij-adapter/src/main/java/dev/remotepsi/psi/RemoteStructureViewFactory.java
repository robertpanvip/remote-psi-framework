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
import com.intellij.psi.PsiNamedElement;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.Icon;

/**
 * 方案 A：结构视图 EP。基于 Snapshot 的 PSI 节点树，零 RPC。
 * 只把“命名节点”（函数/参数）呈现为结构树元素，与 RemotePsiFactory 的分派一致。
 */
public final class RemoteStructureViewFactory implements PsiStructureViewFactory {
    @Override
    public @Nullable StructureViewBuilder getStructureViewBuilder(@NotNull PsiFile psiFile) {
        if (!(psiFile instanceof RemotePsiFile)) return null;
        return new TreeBasedStructureViewBuilder() {
            @Override
            public @NotNull StructureViewModel createStructureViewModel(@Nullable Editor editor) {
                return new StructureViewModelBase(psiFile, editor,
                        new RemoteStructureElement(psiFile)) {
                    @Override
                    public boolean isSuitable(PsiElement element) {
                        return element instanceof RemotePsiFile
                                || element instanceof PsiNamedElement;
                    }
                };
            }
        };
    }

    /** 结构树元素：包裹一个 PSI 节点，递归暴露命名子节点。 */
    static final class RemoteStructureElement implements StructureViewTreeElement {
        private final PsiElement element;

        RemoteStructureElement(PsiElement element) { this.element = element; }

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
                    if (element instanceof PsiNamedElement) {
                        String n = ((PsiNamedElement) element).getName();
                        if (n != null && !n.isEmpty()) return n;
                    }
                    return element instanceof RemotePsiFile
                            ? ((RemotePsiFile) element).getName() : element.getText();
                }
                @Override public String getLocationString() { return null; }
                @Override public @Nullable Icon getIcon(boolean unused) { return null; }
            };
        }

        @Override
        public @NotNull TreeElement[] getChildren() {
            PsiElement[] named = collectNamedChildren(element);
            TreeElement[] out = new TreeElement[named.length];
            for (int i = 0; i < named.length; i++) out[i] = new RemoteStructureElement(named[i]);
            return out;
        }

        /** 深度优先收集直接命名后代（跳过匿名包装节点）。 */
        private static PsiElement[] collectNamedChildren(PsiElement parent) {
            java.util.List<PsiElement> out = new java.util.ArrayList<>();
            for (PsiElement c : parent.getChildren()) {
                if (c instanceof PsiNamedElement) {
                    String n = ((PsiNamedElement) c).getName();
                    if (n != null && !n.isEmpty()) out.add(c);
                } else {
                    out.addAll(java.util.Arrays.asList(collectNamedChildren(c)));
                }
            }
            return out.toArray(PsiElement.EMPTY_ARRAY);
        }
    }
}
