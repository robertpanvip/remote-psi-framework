package tsgo

import (
	"encoding/json"
	"testing"
)

// TestHoverTextFromLsp 覆盖 LSP hover.contents 的四种联合类型形态，
// 确保生产 service 的文本提取与 inproc 引擎 hoverText 语义一致。
func TestHoverTextFromLsp(t *testing.T) {
	cases := []struct {
		name string
		raw  string
		want string
	}{
		{"markup markdown", `{"kind":"markdown","value":"function add(a: number, b: number): number"}`,
			"function add(a: number, b: number): number"},
		{"markup plaintext", `{"kind":"plaintext","value":"const x: string"}`,
			"const x: string"},
		{"plain string", `"var n = 42"`, "var n = 42"},
		{"marked string object", `{"language":"typescript","value":"let y: boolean"}`,
			"let y: boolean"},
		{"marked string array", `[{"language":"ts","value":""},{"language":"ts","value":"class Foo"}]`,
			"class Foo"},
		{"null", `null`, ""},
		{"empty", ``, ""},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			got := hoverTextFromLsp(json.RawMessage(c.raw))
			if got != c.want {
				t.Fatalf("hoverTextFromLsp(%s) = %q, want %q", c.raw, got, c.want)
			}
		})
	}
}
