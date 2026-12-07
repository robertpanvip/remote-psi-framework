package dev.remotepsi.psi;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiManager;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;

/**
 * 远程命名元素：实现 {@link com.intellij.psi.PsiNamedElement}，支持 getName / setName。
 *
 * <p>setName 遵循架构约束——不原地改 PSI，而是把名字出现位置翻译成 UTF-16 文本编辑，
 * 经 {@link RemoteDocumentEdits} 应用到底层 Document，由 Go 权威重解析并换代
 * （Phase 9 第四阶段）。名字在节点文本中的定位用 {@code node.name()} 在文本内查找：
 * toy 语法下函数名/参数名都是其节点文本的子串，稳定且可验证。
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
        String oldName = getName();
        if (oldName == null || oldName.isEmpty()) {
            throw new IncorrectOperationException("named node has no name text to replace: " + this);
        }
        // 名字作为子串出现在节点文本中（toy: func <name> / 参数 token）。
        // 用 UTF-16 索引定位，得到绝对偏移 [start, start+oldName.length())。
        String nodeText = snapshot.textOf(node);
        int rel = nodeText.indexOf(oldName);
        if (rel < 0) {
            throw new IncorrectOperationException(
                    "name '" + oldName + "' not found in node text '" + nodeText + "'");
        }
        int startUtf16 = node.startUtf16() + rel;
        RemoteDocumentEdits.apply(this, java.util.List.of(
                new RemoteDocumentEdits.TextEdit(startUtf16, startUtf16 + oldName.length(), name)));
        return this;
    }

    /** 名称标识符的文本偏移，用于导航定位。 */
    public int getNameIdentifierOffset() {
        return node.startUtf16();
    }
}
