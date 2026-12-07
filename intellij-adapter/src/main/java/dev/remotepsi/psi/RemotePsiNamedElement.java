package dev.remotepsi.psi;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiManager;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;

/**
 * 远程命名元素：实现 {@link com.intellij.psi.PsiNamedElement}，支持 getName。
 *
 * <p>setName 遵循架构约束——不允许直接改 PSI，抛 IncorrectOperationException，
 * 重命名必须经 Document TextEdit 由 Go 重新生成 Snapshot（Phase 7）。
 */
public class RemotePsiNamedElement extends RemotePsiElement
        implements com.intellij.psi.PsiNamedElement {

    public RemotePsiNamedElement(PsiManager manager, RemoteLanguage language,
                                 SnapshotReader snapshot, SnapshotReader.NodeView node,
                                 RemotePsiFactory factory, RemotePsiFile containingFile) {
        super(manager, language, snapshot, node, factory, containingFile);
    }

    @Override
    public String getName() {
        String n = node.name();
        return n.isEmpty() ? null : n;
    }

    @Override
    public PsiElement setName(String name) throws IncorrectOperationException {
        throw new IncorrectOperationException(
                "Rename must go through Document/RemoteSemanticRpcClient, not direct PSI mutation");
    }

    /** 名称标识符的文本偏移，用于导航定位。 */
    public int getNameIdentifierOffset() {
        return node.startUtf16();
    }
}
