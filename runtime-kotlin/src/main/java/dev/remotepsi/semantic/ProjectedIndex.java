package dev.remotepsi.semantic;

import dev.remotepsi.lifecycle.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 跨文档投影索引（Phase 11 路线①）的 Java 侧本地倒排表。
 *
 * <p>由 Go 侧一次性投影快照构建，之后所有查询在本地内存完成——零 RPC、零阻塞。
 * 这是"跨文件索引能力"而非"平台索引对象"：不依赖 getNode()/本地 AST/stub index，
 * 因此不触碰方案 A 的三条架构前提。
 *
 * <p>正确性约束：
 * <ul>
 *   <li>身份键是 (documentId, nodeId) 二元组——nodeId 基于结构路径，跨文档会碰撞。</li>
 *   <li>快照带 generation；换代后旧投影整体作废，查询返回空，绝不混用两代数据。</li>
 * </ul>
 */
public final class ProjectedIndex {
    public static final int KIND_DEFINITION = 1;
    public static final int KIND_REFERENCE = 2;

    /** 一条跨文档可寻址的符号记录。 */
    public static final class Entry {
        public final long documentId;
        public final long nodeId;
        public final String name;
        public final int kind;
        public final int startUtf16;
        public final int endUtf16;

        Entry(long documentId, long nodeId, String name, int kind, int startUtf16, int endUtf16) {
            this.documentId = documentId;
            this.nodeId = nodeId;
            this.name = name;
            this.kind = kind;
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
        }

        public boolean isDefinition() { return kind == KIND_DEFINITION; }
        public boolean isReference() { return kind == KIND_REFERENCE; }

        /** 身份键：跨文档 nodeId 会碰撞，必须带 documentId。 */
        private DocNodeKey key() { return new DocNodeKey(documentId, nodeId); }

        @Override public String toString() {
            return "Entry{doc=" + Long.toUnsignedString(documentId)
                    + ", node=" + Long.toUnsignedString(nodeId)
                    + ", " + name + ", kind=" + kind + "}";
        }
    }

    private static final class DocNodeKey {
        final long documentId;
        final long nodeId;
        DocNodeKey(long documentId, long nodeId) {
            this.documentId = documentId;
            this.nodeId = nodeId;
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof DocNodeKey)) return false;
            DocNodeKey k = (DocNodeKey) o;
            return documentId == k.documentId && nodeId == k.nodeId;
        }
        @Override public int hashCode() {
            return Long.hashCode(documentId) * 31 + Long.hashCode(nodeId);
        }
    }

    private final long generation;
    private final Map<String, List<Entry>> byName;
    private final Map<DocNodeKey, Entry> byKey;
    private final List<Entry> all;

    private ProjectedIndex(long generation, Map<String, List<Entry>> byName,
                           Map<DocNodeKey, Entry> byKey, List<Entry> all) {
        this.generation = generation;
        this.byName = byName;
        this.byKey = byKey;
        this.all = all;
    }

    /** 空投影（Generation 0），用于未预取时保持零 RPC 回退。 */
    public static ProjectedIndex empty() {
        return new ProjectedIndex(0, new HashMap<>(), new HashMap<>(), new ArrayList<>());
    }

    /** 从 PROJECT_SNAPSHOT 响应构建本地倒排表。 */
    public static ProjectedIndex fromResponse(Map<String, Object> r) {
        long gen = Json.asLong(r.get("generation"));
        Map<String, List<Entry>> byName = new HashMap<>();
        Map<DocNodeKey, Entry> byKey = new HashMap<>();
        List<Entry> all = new ArrayList<>();
        for (Object o : Json.asArray(r.get("projectEntries"))) {
            Map<String, Object> m = Json.asObject(o);
            Entry e = new Entry(
                    Json.asLong(m.get("documentId")),
                    Json.asLong(m.get("nodeId")),
                    String.valueOf(m.get("name")),
                    (int) Json.asLong(m.get("kind")),
                    (int) Json.asLong(m.get("startUtf16")),
                    (int) Json.asLong(m.get("endUtf16")));
            all.add(e);
            byName.computeIfAbsent(e.name, k -> new ArrayList<>()).add(e);
            byKey.put(e.key(), e);
        }
        return new ProjectedIndex(gen, byName, byKey, all);
    }

    public long generation() { return generation; }
    public int size() { return all.size(); }
    public boolean isEmpty() { return all.isEmpty(); }

    /** 按名字精确查询所有文档的符号（全局符号搜索基座）。 */
    public List<Entry> lookup(String name) {
        List<Entry> rs = byName.get(name);
        return rs == null ? Collections.emptyList() : Collections.unmodifiableList(rs);
    }

    /** 所有文档里名为 name 的定义。 */
    public List<Entry> definitions(String name) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : lookup(name)) if (e.isDefinition()) out.add(e);
        return out;
    }

    /**
     * 跨文档解析：把 (documentId,nodeId) 引用解析到任意文档的同名定义。
     * 返回 Entry；无定义或输入不是引用返回 null。
     */
    public Entry resolve(long documentId, long nodeId) {
        Entry ref = byKey.get(new DocNodeKey(documentId, nodeId));
        if (ref == null || !ref.isReference()) return null;
        List<Entry> defs = definitions(ref.name);
        return defs.isEmpty() ? null : defs.get(0);
    }

    /** 跨文档查找引用某定义的所有位置。 */
    public List<Entry> findUsages(long documentId, long nodeId) {
        Entry def = byKey.get(new DocNodeKey(documentId, nodeId));
        if (def == null || !def.isDefinition()) return Collections.emptyList();
        List<Entry> out = new ArrayList<>();
        for (Entry e : lookup(def.name)) if (e.isReference()) out.add(e);
        return out;
    }

    /** 名字前缀/contains 查询，供全局符号搜索（Ctrl+Shift+N 风格）。 */
    public List<Entry> searchByName(String query, boolean prefixOnly) {
        if (query == null || query.isEmpty()) return Collections.emptyList();
        List<Entry> out = new ArrayList<>();
        for (Map.Entry<String, List<Entry>> kv : byName.entrySet()) {
            boolean match = prefixOnly ? kv.getKey().startsWith(query) : kv.getKey().contains(query);
            if (match) out.addAll(kv.getValue());
        }
        return out;
    }

    /** 全部符号（诊断/测试枚举）。 */
    public List<Entry> allEntries() { return Collections.unmodifiableList(all); }
}
