package main

import (
	"testing"

	"remote-psi/runtime-go/gx"
	"remote-psi/runtime-go/semantic"
)

const protoSample = `package main

pub func Greet(name string) string { return name }
func main() { let x = Greet("hi"); Greet(x) }
`

func newTestServer(t *testing.T) (*server, string) {
	t.Helper()
	s := &server{svc: gx.NewService(t.TempDir())}
	uri := "file:///gx/proto.gx"
	r := s.dispatch(&command{
		Op: "OPEN_DOCUMENT", URI: uri, Text: protoSample,
		Version: 3, SnapshotID: 9001, DocumentID: 7001,
	})
	if !r.OK {
		t.Fatalf("OPEN_DOCUMENT failed: %s", r.Error)
	}
	if r.LanguageID != 6 || r.NodeCount <= 0 || r.SnapshotPath == "" {
		t.Fatalf("OPEN_DOCUMENT meta bad: %+v", r)
	}
	return s, uri
}

func TestDispatchByIDPath(t *testing.T) {
	s, uri := newTestServer(t)

	// 用位置查询拿到 Greet 的定义 NodeID，再走 by-ID 主路径。
	def := s.dispatch(&command{Op: "DEFINITION", URI: uri, Line: 3, ByteCol: 24})
	if !rOK(def, t) || def.Definition == nil || def.Definition.Name != "Greet" {
		t.Fatalf("DEFINITION = %+v", def)
	}
	defID := def.Definition.NodeID
	if defID == 0 {
		t.Fatal("definition node id is 0")
	}

	hover := s.dispatch(&command{Op: "HOVER_BY_ID", URI: uri, NodeID: flexUint64(defID)})
	if !rOK(hover, t) || hover.Hover == nil || hover.Hover.Name != "Greet" {
		t.Fatalf("HOVER_BY_ID = %+v", hover)
	}

	usages := s.dispatch(&command{Op: "FIND_USAGES", URI: uri, NodeID: flexUint64(defID)})
	if !rOK(usages, t) || len(usages.Usages) != 2 {
		t.Fatalf("FIND_USAGES = %+v, want 2 usages", usages)
	}

	ren := s.dispatch(&command{Op: "RENAME", URI: uri, NodeID: flexUint64(defID), NewName: "Salute"})
	if !rOK(ren, t) || len(ren.Edits) != 3 {
		t.Fatalf("RENAME = %+v, want 3 edits", ren)
	}
	for _, e := range ren.Edits {
		if e.Replacement != "Salute" {
			t.Errorf("replacement = %q", e.Replacement)
		}
	}
}

func TestDispatchPositionPath(t *testing.T) {
	s, uri := newTestServer(t)

	hover := s.dispatch(&command{Op: "HOVER", URI: uri, Line: 3, ByteCol: 24})
	if !rOK(hover, t) || hover.Hover == nil || hover.Hover.Name != "Greet" {
		t.Fatalf("HOVER = %+v", hover)
	}

	refs := s.dispatch(&command{Op: "REFERENCES", URI: uri, Line: 3, ByteCol: 24})
	if !rOK(refs, t) || len(refs.References) != 2 {
		t.Fatalf("REFERENCES = %+v, want 2", refs)
	}

	toks := s.dispatch(&command{Op: "SEMANTIC_TOKENS", URI: uri})
	if !rOK(toks, t) || len(toks.SemanticTokens) == 0 {
		t.Fatalf("SEMANTIC_TOKENS = empty")
	}
	seenFunc := false
	for _, tk := range toks.SemanticTokens {
		if tk.Name == "Greet" && tk.Role == semantic.RoleFunction {
			seenFunc = true
		}
	}
	if !seenFunc {
		t.Error("no Greet function semantic token")
	}
}

func TestDispatchStaleRejected(t *testing.T) {
	s, uri := newTestServer(t)
	// 文档版本是 3；期望版本 2 的语义请求应被拒绝。
	r := s.dispatch(&command{Op: "SEMANTIC_TOKENS", URI: uri, ExpectedVersion: 2})
	if r.OK {
		t.Fatal("stale request should be rejected")
	}
	if r.Error == "" || !contains(r.Error, "stale") {
		t.Fatalf("stale error = %q", r.Error)
	}
	// 版本匹配应放行。
	r = s.dispatch(&command{Op: "SEMANTIC_TOKENS", URI: uri, ExpectedVersion: 3})
	if !r.OK {
		t.Fatalf("matching version rejected: %s", r.Error)
	}
}

func TestDispatchUnknownOp(t *testing.T) {
	s, uri := newTestServer(t)
	r := s.dispatch(&command{Op: "NOPE", URI: uri})
	if r.OK {
		t.Fatal("unknown op should fail")
	}
}

func TestFlexUint64String(t *testing.T) {
	var v flexUint64
	if err := v.UnmarshalJSON([]byte(`"18446744073709551615"`)); err != nil {
		t.Fatal(err)
	}
	if v.u64() != ^uint64(0) {
		t.Fatalf("v = %d", v.u64())
	}
}

func rOK(r response, t *testing.T) bool {
	t.Helper()
	if !r.OK {
		t.Logf("response error: %s", r.Error)
		return false
	}
	return true
}

func contains(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}
