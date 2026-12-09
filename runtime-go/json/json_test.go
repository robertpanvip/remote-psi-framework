package json

import (
	"encoding/base64"
	"fmt"
	"os"
	"strings"
	"testing"
)

func min(a, b int) int { if a < b { return a }; return b }

func readCases(t *testing.T, path string) []string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read cases %s: %v", path, err)
	}
	var cases []string
	for _, line := range strings.Split(string(data), "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		b, err := base64.StdEncoding.DecodeString(line)
		if err != nil {
			t.Fatalf("bad base64: %v", err)
		}
		cases = append(cases, string(b))
	}
	return cases
}

func dumpOneCase(src string) string {
	var b strings.Builder
	b.WriteString("=== SRC ")
	b.WriteString(quote(src))
	b.WriteString(" ===\nTREE: ")
	b.WriteString(Parse(src).DumpSEXpr())
	b.WriteString("\nTOKENS:\n")
	b.WriteString(dumpTokens(lex(src)))
	return b.String()
}

// TestParityWithIDEA 把 Go 移植版输出与 IDEA 官方插件 dump 逐字节比对。
func TestParityWithIDEA(t *testing.T) {
	baseline := os.Getenv("RPSI_JSON_IDEA_BASELINE")
	if baseline == "" {
		baseline = "testdata/idea-dump.txt"
	}
	casesPath := os.Getenv("RPSI_JSON_CASES")
	if casesPath == "" {
		casesPath = "../../testdata/parity/json-cases.txt"
	}
	cases := readCases(t, casesPath)
	ideaBytes, err := os.ReadFile(baseline)
	if err != nil {
		t.Fatalf("read baseline: %v", err)
	}
	idea := string(ideaBytes)
	// 按 "=== SRC " 切片，逐个用例比对
	parts := strings.Split(idea, "=== SRC ")
	var ideaBlocks []string
	for _, p := range parts[1:] {
		ideaBlocks = append(ideaBlocks, "=== SRC "+p)
	}
	if len(ideaBlocks) != len(cases) {
		t.Fatalf("baseline blocks=%d cases=%d", len(ideaBlocks), len(cases))
	}

	var treeOK, tokenOK, mismatch int
	for i, src := range cases {
		got := strings.TrimRight(dumpOneCase(src), "\n")
		want := strings.TrimRight(ideaBlocks[i], "\n")
		if got == want {
			treeOK++
			tokenOK++
			continue
		}
		mismatch++
		// 分别定位是 TREE 还是 TOKENS 差异
		gotTree := strings.SplitN(got, "\nTOKENS:\n", 2)
		wantTree := strings.SplitN(want, "\nTOKENS:\n", 2)
		if len(gotTree) == 2 && len(wantTree) == 2 {
			if gotTree[0] == wantTree[0] {
				tokenOK++
			} else if gotTree[1] == wantTree[1] {
				treeOK++
			}
		}
		if mismatch <= 3 {
			// 定位首个差异字节
			pos := -1
			for k := 0; k < len(got) && k < len(want); k++ {
				if got[k] != want[k] { pos = k; break }
			}
			if pos < 0 && len(got) != len(want) { pos = min(len(got), len(want)) }
			t.Errorf("case %d src=%q firstDiff=%d len(got)=%d len(want)=%d", i, src, pos, len(got), len(want))
			if pos >= 0 {
				gEnd, wEnd := pos+40, pos+40
				if gEnd > len(got) { gEnd = len(got) }
				if wEnd > len(want) { wEnd = len(want) }
				t.Errorf("  GOT[%d:]=%q", pos, got[pos:gEnd])
				t.Errorf("  WANT[%d:]=%q", pos, want[pos:wEnd])
			}
		}
	}
	fmt.Printf("[JSONPARITY] total=%d treeOK=%d tokenOK=%d mismatch=%d\n",
		len(cases), treeOK, tokenOK, mismatch)
	if mismatch > 0 {
		t.Fatalf("%d/%d cases mismatch", mismatch, len(cases))
	}
}
