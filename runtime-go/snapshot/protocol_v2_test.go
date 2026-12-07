package snapshot

import (
	"testing"
)

// TestProtocolV2HeaderFields 验证 v2 新增的 languageId/parserVersion/reserved
// 在 Build -> Decode 链路上逐字节保持一致。
func TestProtocolV2HeaderFields(t *testing.T) {
	cases := []struct {
		name    string
		lang    uint32
		parser  uint32
		wantLng uint32
		wantPv  uint32
	}{
		{"defaults (0 -> toy/1)", 0, 0, LanguageIDToy, 1},
		{"toy explicit", LanguageIDToy, 3, LanguageIDToy, 3},
		{"future language 42", 42, 7, 42, 7},
	}
	src := "func add(a, b) { return a; }"
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			data, err := Build(&BuilderInput{
				SessionID: 1, DocumentID: 2, TreeID: 3, SnapshotID: 4,
				DocumentVersion: 5, SourceText: src,
				Nodes: []LogicalNode{{NodeID: 1, TypeID: 1, StartByte: 0, EndByte: uint32(len(src))}},
				LanguageID: c.lang, ParserVersion: c.parser,
			})
			if err != nil {
				t.Fatal(err)
			}
			if err := SanityCheck(data); err != nil {
				t.Fatal(err)
			}
			h, err := DecodeHeader(data)
			if err != nil {
				t.Fatal(err)
			}
			if h.ProtocolVersion != 2 {
				t.Fatalf("protocol version=%d want 2", h.ProtocolVersion)
			}
			if h.HeaderSize != 136 {
				t.Fatalf("header size=%d want 136", h.HeaderSize)
			}
			if h.LanguageID != c.wantLng {
				t.Fatalf("languageId=%d want %d", h.LanguageID, c.wantLng)
			}
			if h.ParserVersion != c.wantPv {
				t.Fatalf("parserVersion=%d want %d", h.ParserVersion, c.wantPv)
			}
			if h.Reserved != 0 {
				t.Fatalf("reserved=%d want 0", h.Reserved)
			}
			if h.NodeTableOffset != uint64(HeaderSize) {
				t.Fatalf("nodeTableOffset=%d want %d", h.NodeTableOffset, HeaderSize)
			}
		})
	}
}

// TestNodeIdIndependentOfLanguage 验证关键设计决策：languageId 存在 Header 中，
// 局部 typeId 与 nodeId 派生不受语言身份影响。同一棵树以不同 languageId 发布，
// nodeId 必须逐一相同——这保证多语言扩展不会破坏 ID 稳定性（Phase 2 契约）。
func TestNodeIdIndependentOfLanguage(t *testing.T) {
	src := "func add(a) { return a; }"
	build := func(lang uint32) map[uint64]uint32 {
		// 用相同的逻辑节点（含稳定的 NodeID）构建，改变 languageId。
		nodes := []LogicalNode{
			{NodeID: 100, TypeID: 1, StartByte: 0, EndByte: uint32(len(src))},
			{NodeID: 200, TypeID: 2, ParentID: 100, Name: "add", StartByte: 5, EndByte: 8},
		}
		data, err := Build(&BuilderInput{
			DocumentID: 1, SnapshotID: 1, DocumentVersion: 1,
			SourceText: src, Nodes: nodes, LanguageID: lang,
		})
		if err != nil {
			t.Fatal(err)
		}
		h, _ := DecodeHeader(data)
		out := map[uint64]uint32{}
		for i := uint64(0); i < h.NodeTableCount; i++ {
			off := h.NodeTableOffset + i*uint64(NodeRecordSize)
			n, _ := DecodeNode(data[off : off+uint64(NodeRecordSize)])
			out[n.NodeID] = n.TypeID
		}
		return out
	}
	a := build(1)
	b := build(42)
	if len(a) != len(b) {
		t.Fatalf("node count differs across language: %d vs %d", len(a), len(b))
	}
	for id, typ := range a {
		if b[id] != typ {
			t.Fatalf("nodeId %d type differs across language: %d vs %d", id, typ, b[id])
		}
	}
}
