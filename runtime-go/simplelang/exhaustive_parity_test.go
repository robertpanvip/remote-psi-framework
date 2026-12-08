package simplelang

import (
	"encoding/base64"
	"os"
	"strings"
	"testing"
)

// readExhaustiveCases 读取共享穷举清单（Base64(UTF-8) 每行一条，顺序敏感）。
func readExhaustiveCases(t *testing.T, path string) []string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read exhaustive cases %s: %v", path, err)
	}
	var cases []string
	for i, line := range strings.Split(string(data), "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		b, err := base64.StdEncoding.DecodeString(line)
		if err != nil {
			t.Fatalf("case line %d: bad base64: %v", i+1, err)
		}
		cases = append(cases, string(b))
	}
	return cases
}

// dumpOneCase 导出与 IDEA 侧完全同格式的单用例 dump。
func dumpOneCase(src string) string {
	var b strings.Builder
	b.WriteString("=== SRC ")
	b.WriteString(quote(src))
	b.WriteString(" ===\nTREE: ")
	b.WriteString(Parse(src).DumpSEXpr())
	b.WriteString("\nTOKENS:\n")
	for _, tk := range Lex(src) {
		b.WriteString(string(tk.Type))
		b.WriteString("[")
		b.WriteString(itoa(tk.StartUTF16))
		b.WriteString(",")
		b.WriteString(itoa(tk.EndUTF16))
		b.WriteString(") ")
		b.WriteString(quote(tk.Text))
		b.WriteString("\n")
	}
	return b.String()
}

// TestExhaustiveParityWithIDEA 对全语法穷举清单逐例逐字节比对 IDEA 原生 PSI dump。
// 基线由 intellij-adapter/run_idea_dump.sh 在真实 IDEA 2026.2 平台生成。
func TestExhaustiveParityWithIDEA(t *testing.T) {
	cases := readExhaustiveCases(t, "../../testdata/parity/simple-cases.txt")
	want, err := os.ReadFile("testdata/idea-dump-exhaustive.txt")
	if err != nil {
		t.Fatalf("read IDEA exhaustive baseline: %v (run intellij-adapter/run_idea_dump.sh <out>)", err)
	}
	parts := strings.Split(string(want), "=== SRC ")
	if len(parts) != len(cases)+1 {
		t.Fatalf("baseline has %d cases, manifest has %d", len(parts)-1, len(cases))
	}
	fails := 0
	for i, src := range cases {
		got := strings.TrimPrefix(dumpOneCase(src), "=== SRC ")
		if got != parts[i+1] {
			if fails < 10000 {
				t.Errorf("case %d src=%q\n--- GOT ---\n%s\n--- WANT ---\n%s", i, src, got, parts[i+1])
			}
			fails++
		}
	}
	if fails > 0 {
		t.Fatalf("exhaustive parity: %d/%d cases differ", fails, len(cases))
	}
	t.Logf("exhaustive parity OK: %d cases", len(cases))
}
