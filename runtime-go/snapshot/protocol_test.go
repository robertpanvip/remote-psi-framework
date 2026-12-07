package snapshot

import (
	"testing"
)

const (
	TypeFile     uint32 = 1
	TypeFunction uint32 = 2
)

func TestHeaderRoundTrip(t *testing.T) {
	h := &SnapshotHeader{
		Magic: Magic, ProtocolVersion: ProtocolVersion, HeaderSize: HeaderSize,
		SessionID: 1, DocumentID: 100, TreeID: 1001, SnapshotID: 5001,
		DocumentVersion: 7, RootNodeIndex: 0, NodeTableOffset: uint64(HeaderSize),
		NodeTableCount: 3, StringTableOffset: uint64(HeaderSize) + 3*64, StringTableSize: 16,
		SourceTextOffset: uint64(HeaderSize) + 3*64 + 16, SourceTextSize: 42, TotalSize: uint64(HeaderSize) + 3*64 + 16 + 42,
		LanguageID: LanguageIDToy, ParserVersion: 2, Reserved: 0,
	}
	b := EncodeHeader(h)
	if len(b) != int(HeaderSize) {
		t.Fatalf("encoded header len=%d want=%d", len(b), HeaderSize)
	}
	h2, err := DecodeHeader(b)
	if err != nil {
		t.Fatal(err)
	}
	if *h2 != *h {
		t.Fatalf("header roundtrip mismatch:\n got=%+v\nwant=%+v", *h2, *h)
	}
}

func TestNodeRoundTrip(t *testing.T) {
	n := &NodeRecord{
		NodeID: 123456, TypeID: 2, Flags: FlagNamed, ParentIndex: 0,
		FirstChildIndex: 2, NextSiblingIndex: InvalidIndex,
		StartUTF16: 4, EndUTF16: 8, StartByte: 6, EndByte: 14,
		NameOffset: 3, NameLength: 4,
	}
	b := EncodeNode(n)
	if len(b) != int(NodeRecordSize) {
		t.Fatalf("encoded node len=%d want=%d", len(b), NodeRecordSize)
	}
	n2, err := DecodeNode(b)
	if err != nil {
		t.Fatal(err)
	}
	if *n2 != *n {
		t.Fatalf("node roundtrip mismatch:\n got=%+v\nwant=%+v", *n2, *n)
	}
}

func TestUTF16Offset(t *testing.T) {
	// "a你😀b": a=1unit, 你=1unit(3bytes), 😀=2units(4bytes), b=1unit => 总 5 units
	src := []byte("a你😀b")
	cases := []struct {
		byteOff int
		wantU16 uint32
	}{
		{0, 0},
		{1, 1},  // 到 'a' 之后
		{4, 2},  // 到 '你' 之后 (1+3)
		{8, 4},  // 到 '😀' 之后 (1+3+4)
		{9, 5},  // 到 'b' 之后
	}
	for _, c := range cases {
		got := utf16Offset(src, c.byteOff)
		if got != c.wantU16 {
			t.Errorf("utf16Offset(%d)=%d want %d", c.byteOff, got, c.wantU16)
		}
	}
	_ = utf16Len("a你😀b")
}

func TestBuildAndSanity(t *testing.T) {
	in := &BuilderInput{
		SessionID: 1, DocumentID: 100, TreeID: 1001, SnapshotID: 5001,
		DocumentVersion: 1, SourceText: "func 加法(甲) { return 甲; }",
		Nodes: []LogicalNode{
			{NodeID: 1, TypeID: TypeFile, StartByte: 0, EndByte: 30},
			{NodeID: 2, TypeID: TypeFunction, ParentID: 1, Name: "加法", StartByte: 0, EndByte: 30},
		},
	}
	data, err := Build(in)
	if err != nil {
		t.Fatal(err)
	}
	if err := SanityCheck(data); err != nil {
		t.Fatal(err)
	}
	h, _ := DecodeHeader(data)
	if h.NodeTableCount != 2 {
		t.Fatalf("node count=%d", h.NodeTableCount)
	}
	// 读取第二个节点（函数节点，带 name），验证 name 指向的 UTF-8 文本
	n, _ := DecodeNode(data[h.NodeTableOffset+uint64(NodeRecordSize) : h.NodeTableOffset+2*uint64(NodeRecordSize)])
	if n.NameLength != uint32(len("加法")) {
		t.Fatalf("name len=%d want=%d", n.NameLength, len("加法"))
	}
	nameBytes := data[h.StringTableOffset+uint64(n.NameOffset) : h.StringTableOffset+uint64(n.NameOffset)+uint64(n.NameLength)]
	if string(nameBytes) != "加法" {
		t.Fatalf("name=%q want 加法", string(nameBytes))
	}
}
