// Package semantic 的跨文档投影索引（Phase 11 路线①）。
//
// 设计动机：IntelliJ 的 FileBasedIndex/StubIndex 要求"本地全量文件 + 本地 AST +
// 同步增量"三个前提，方案 A（Go 权威 + 只读 Snapshot）三条都不满足。路线①
// 不重建平台索引对象，而是把"跨文件查询能力"本身投影到 Java 内存：
//   - Go 侧持有全量符号表，构建按 name 的倒排表（本文件）；
//   - 一次性投影为紧凑快照，Java 侧读进内存 HashMap，查询零 RPC；
//   - 快照带 generation，与文档换代对齐，过期整体作废。
//
// 关键正确性约束：nodeId 由 tree.stableID 基于结构路径生成，stableID("/file")
// 是常量——不同文档里的同名节点会碰撞。因此投影索引的身份键必须是
// (documentId, nodeId) 二元组，绝不能只用 nodeId。
package semantic

import "sort"

// SymbolRef 是投影索引中的一条符号记录（跨文档可寻址）。
type SymbolRef struct {
	DocumentID uint64 `json:"documentId"`
	NodeID     uint64 `json:"nodeId"`
	Name       string `json:"name"`
	Kind       int    `json:"kind"` // KindDefinition / KindReference
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
}

// ProjectIndex 是跨所有已注册文档的符号倒排表，由 Go 权威维护。
// 每次任何文档换代，generation 自增；Java 侧据此丢弃过期投影。
type ProjectIndex struct {
	generation uint64
	docs       map[uint64]*Table // documentId -> 该文档当前符号表
	byName     map[string][]SymbolRef
	byID       map[docNodeKey]SymbolRef
}

type docNodeKey struct {
	docID  uint64
	nodeID uint64
}

func NewProjectIndex() *ProjectIndex {
	return &ProjectIndex{
		docs:   make(map[uint64]*Table),
		byName: make(map[string][]SymbolRef),
		byID:   make(map[docNodeKey]SymbolRef),
	}
}

// Put 注册/替换一个文档的符号表，并使 generation 自增（换代）。
func (p *ProjectIndex) Put(documentID uint64, table *Table) {
	p.docs[documentID] = table
	p.rebuild()
	p.generation++
}

// Remove 注销一个文档（文件关闭/快照释放），generation 自增。
func (p *ProjectIndex) Remove(documentID uint64) {
	if _, ok := p.docs[documentID]; !ok {
		return
	}
	delete(p.docs, documentID)
	p.rebuild()
	p.generation++
}

// rebuild 从各文档符号表重建两个索引：name 倒排表 + (docId,nodeId) 身份表。
// 排序保证投影结果稳定（Go map 迭代无序会让快照逐字节不稳定）。
func (p *ProjectIndex) rebuild() {
	p.byName = make(map[string][]SymbolRef)
	p.byID = make(map[docNodeKey]SymbolRef)
	ids := make([]uint64, 0, len(p.docs))
	for id := range p.docs {
		ids = append(ids, id)
	}
	sort.Slice(ids, func(i, j int) bool { return ids[i] < ids[j] })
	for _, docID := range ids {
		for _, s := range p.docs[docID].Symbols() {
			ref := SymbolRef{
				DocumentID: docID, NodeID: s.NodeID, Name: s.Name, Kind: s.Kind,
				StartUtf16: s.StartUtf16, EndUtf16: s.EndUtf16,
			}
			p.byName[s.Name] = append(p.byName[s.Name], ref)
			p.byID[docNodeKey{docID, s.NodeID}] = ref
		}
	}
}

func (p *ProjectIndex) Generation() uint64 { return p.generation }
func (p *ProjectIndex) DocumentCount() int { return len(p.docs) }

// Lookup 按名字返回所有文档的符号记录（全局符号搜索的基座）。
func (p *ProjectIndex) Lookup(name string) []SymbolRef {
	return append([]SymbolRef(nil), p.byName[name]...)
}

// Definitions 返回所有文档里名为 name 的定义。
func (p *ProjectIndex) Definitions(name string) []SymbolRef {
	out := make([]SymbolRef, 0)
	for _, r := range p.byName[name] {
		if r.Kind == KindDefinition {
			out = append(out, r)
		}
	}
	return out
}

// Resolve 跨文档解析：把一个引用解析到任意文档里同名的定义。
// 返回目标 (documentId, nodeId)；无定义返回 ok=false。
func (p *ProjectIndex) Resolve(documentID, nodeID uint64) (uint64, uint64, bool) {
	ref, ok := p.byID[docNodeKey{documentID, nodeID}]
	if !ok || ref.Kind != KindReference {
		return 0, 0, false
	}
	defs := p.Definitions(ref.Name)
	if len(defs) == 0 {
		return 0, 0, false
	}
	return defs[0].DocumentID, defs[0].NodeID, true
}

// FindUsages 跨文档查找：返回所有文档里引用该定义名字的符号记录。
func (p *ProjectIndex) FindUsages(documentID, nodeID uint64) []SymbolRef {
	ref, ok := p.byID[docNodeKey{documentID, nodeID}]
	if !ok || ref.Kind != KindDefinition {
		return nil
	}
	out := make([]SymbolRef, 0)
	for _, r := range p.byName[ref.Name] {
		if r.Kind == KindReference {
			out = append(out, r)
		}
	}
	return out
}

// Snapshot 导出紧凑投影快照（按 documentId、name 稳定排序），供 Java 一次性拉走。
type ProjectSnapshot struct {
	Generation uint64      `json:"generation"`
	Entries    []SymbolRef `json:"entries"`
}

func (p *ProjectIndex) Snapshot() ProjectSnapshot {
	entries := make([]SymbolRef, 0)
	for _, rs := range p.byName {
		entries = append(entries, rs...)
	}
	sort.Slice(entries, func(i, j int) bool {
		if entries[i].DocumentID != entries[j].DocumentID {
			return entries[i].DocumentID < entries[j].DocumentID
		}
		if entries[i].Name != entries[j].Name {
			return entries[i].Name < entries[j].Name
		}
		return entries[i].NodeID < entries[j].NodeID
	})
	return ProjectSnapshot{Generation: p.generation, Entries: entries}
}
