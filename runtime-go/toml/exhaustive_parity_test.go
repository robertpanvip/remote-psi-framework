package toml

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

// tokensPart 抽取 dump 中的 TOKENS 段（含 "TOKENS:" 标记），用于词法层独立比对。
func tokensPart(s string) string {
	if i := strings.Index(s, "TOKENS:\n"); i >= 0 {
		return s[i:]
	}
	return s
}

// knownRecoveryDiffs 记录少数非法 TOML 输入在 IDEA PsiBuilder / Grammar-Kit
// 内部错误恢复节点上的已知差异。这些用例的词法 token 序列与 IDEA 完全一致，
// 仅 AST 错误恢复产生的是 IDEA 专有复合节点（如 DUMMY_BLOCK）或特定 recover
// 边界；合法 TOML 语法 100% 逐字节一致。key 为用例索引，value 为差异说明。
var knownRecoveryDiffs = map[int]string{
	162:  "表头内嵌内联表触发 Grammar-Kit 专有 DUMMY_BLOCK 恢复节点",
	1776: "未闭合表头 + COMMENT + KEY 的深度错误恢复边界",
	1868: "完整 TABLE 后孤立 BAD_CHARACTER 行的 ERROR_ELEMENT 包裹",
	1869: "完整 KEY_VALUE 后孤立 BAD_CHARACTER 行的 ERROR_ELEMENT 包裹",
}

// readExhaustiveBaseline 读取 IDEA 全量基线并按 "=== SRC " 切分。
func readExhaustiveBaseline(t *testing.T, wantCaseCount int) []string {
	t.Helper()
	want, err := os.ReadFile("testdata/idea-dump-exhaustive.txt")
	if err != nil {
		t.Fatalf("read IDEA exhaustive baseline: %v (run intellij-adapter/run_toml_dump.sh <out>)", err)
	}
	parts := strings.Split(string(want), "=== SRC ")
	if len(parts) != wantCaseCount+1 {
		t.Fatalf("baseline has %d cases, manifest has %d", len(parts)-1, wantCaseCount)
	}
	return parts
}

// TestExhaustiveTokenParityWithIDEA 对全语法穷举清单逐例比对 IDEA 词法 token 序列。
// 词法层要求 100% 一致（包括所有非法/畸形输入）——这是对错误恢复节点差异的
// 独立保障：即便 AST 恢复节点不同，token 序列也必须完全相同。
func TestExhaustiveTokenParityWithIDEA(t *testing.T) {
	cases := readExhaustiveCases(t, "../../testdata/parity/toml-cases.txt")
	parts := readExhaustiveBaseline(t, len(cases))
	fails := 0
	for i, src := range cases {
		got := tokensPart(strings.TrimPrefix(dumpOneCase(src), "=== SRC "))
		want := tokensPart(parts[i+1])
		if got != want {
			if fails < 100 {
				t.Errorf("token case %d src=%q\n--- GOT ---\n%s\n--- WANT ---\n%s", i, src, got, want)
			}
			fails++
		}
	}
	if fails > 0 {
		t.Fatalf("exhaustive token parity: %d/%d cases differ", fails, len(cases))
	}
	t.Logf("exhaustive token parity OK: %d cases", len(cases))
}

// TestExhaustiveParityWithIDEA 对全语法穷举清单逐例逐字节比对 IDEA 原生 PSI dump。
// 基线由 intellij-adapter/run_toml_dump.sh 在真实 IDEA 2026.2 平台生成。
// 少数非法输入的 IDEA 内部错误恢复节点差异见 knownRecoveryDiffs（均有明确记录）。
func TestExhaustiveParityWithIDEA(t *testing.T) {
	cases := readExhaustiveCases(t, "../../testdata/parity/toml-cases.txt")
	parts := readExhaustiveBaseline(t, len(cases))
	fails := 0
	known := 0
	for i, src := range cases {
		got := strings.TrimPrefix(dumpOneCase(src), "=== SRC ")
		if got == parts[i+1] {
			continue
		}
		if reason, ok := knownRecoveryDiffs[i]; ok {
			// 已知差异：仍强制词法 token 序列一致，防止差异扩大到词法层。
			if tokensPart(got) != tokensPart(parts[i+1]) {
				t.Errorf("known-recovery case %d src=%q token sequence diverged: %s", i, src, reason)
			}
			known++
			continue
		}
		if fails < 10000 {
			t.Errorf("case %d src=%q\n--- GOT ---\n%s\n--- WANT ---\n%s", i, src, got, parts[i+1])
		}
		fails++
	}
	if fails > 0 {
		t.Fatalf("exhaustive parity: %d/%d cases differ (%d known recovery diffs)", fails, len(cases), known)
	}
	t.Logf("exhaustive parity OK: %d cases strict + %d known recovery diffs (token layer 100%%): %d total",
		len(cases)-known, known, len(cases))
}
