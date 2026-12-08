// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— id 注册表。
//
// 用户锁定的架构（2026-12-08）：
//   1. Java 用 PsiBuilder 建原生 PSI 树（docs/15 已跑通）；
//   2. 每个 PSI 元素在创建后分配一个唯一 id；
//   3. PSI 方法全部改成 byId 签名；
//   4. Go 只传 id、只收 id（文本由 Go 本地 SourceText + range 读取，不跨语言）。
//
// 本类是 id ↔ ASTNode 的双向注册表。id 用树的前序序号（uint64，从 0 起），
// 建树后一次 AST 前序遍历建立。核心存 ASTNode 而非 PsiElement——叶子 token 的
// PsiElement.getNode() 可能与原 ASTNode 不是同一对象，elementType 判定必须走
// ASTNode 才稳定。Go 侧持有同一套 id（由协议事件顺序确定），跨语言只有整数。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiElement;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

public final class PsiHandleRegistry {
    /** 空句柄。Go 侧统一用 UINT64_MAX / -1 表示。 */
    public static final long NULL_ID = -1L;

    private final List<ASTNode> byId = new ArrayList<>();
    private final IdentityHashMap<ASTNode, Long> byNode = new IdentityHashMap<>();

    /** 注册单个 AST 节点，已注册则返回既有 id（幂等）。 */
    public long register(ASTNode node) {
        if (node == null) return NULL_ID;
        Long existing = byNode.get(node);
        if (existing != null) return existing;
        long id = byId.size();
        byId.add(node);
        byNode.put(node, id);
        return id;
    }

    /** 注册单个 PsiElement（取其 AST 节点），用于语义链路上发现的新节点。 */
    public long register(PsiElement e) {
        return e == null ? NULL_ID : register(e.getNode());
    }

    /**
     * AST 前序遍历整棵树并为每个节点分配 id。根节点固定为 0。
     * 必须走 AST 树（ASTNode.getFirstChildNode），不能用 PsiElement.getChildren()：
     * 后者会跳过部分叶子 token（KEY/SEPARATOR/VALUE），导致引用节点无法注册。
     * Go 事件本来就是 AST 级别，AST 遍历与 Snapshot NodeRecord 一一对应。
     */
    public long indexTree(PsiElement root) {
        byId.clear();
        byNode.clear();
        if (root == null) return NULL_ID;
        ASTNode ast = root.getNode();
        if (ast == null) return NULL_ID;
        walkAst(ast);
        return 0L;
    }

    private void walkAst(ASTNode node) {
        register(node);
        for (ASTNode c = node.getFirstChildNode(); c != null; c = c.getTreeNext()) {
            walkAst(c);
        }
    }

    /** id → ASTNode。越界 / NULL_ID 返回 null。 */
    public ASTNode node(long id) {
        if (id < 0 || id >= byId.size()) return null;
        return byId.get((int) id);
    }

    /** id → PsiElement。 */
    public PsiElement get(long id) {
        ASTNode n = node(id);
        return n == null ? null : n.getPsi();
    }

    /** ASTNode → id。未注册返回 NULL_ID。 */
    public long idOfNode(ASTNode node) {
        Long id = node == null ? null : byNode.get(node);
        return id == null ? NULL_ID : id;
    }

    /** PsiElement → id（先取 element 自己的 node；若为未注册的包装 node 则全表按 identity 找其 psi）。 */
    public long idOf(PsiElement e) {
        if (e == null) return NULL_ID;
        long id = idOfNode(e.getNode());
        if (id != NULL_ID) return id;
        // 叶子节点：getPsi().getNode() 可能返回不同的包装 node，按 psi identity 兜底。
        for (long i = 0; i < byId.size(); i++) {
            if (e == byId.get((int) i).getPsi()) return i;
        }
        return NULL_ID;
    }

    public int size() { return byId.size(); }
}
