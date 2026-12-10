// simplewriter 生成 Simple Language(languageId=3) Snapshot，供阶段 4 建树基准：
// 原生 IDEA Parser vs Go Parser + PsiBuilder，用【同一份源码】建树对比完整耗时。
package main

import (
	"flag"
	"fmt"
	"os"
	"strings"

	"remote-psi/runtime-go/simplelang"
	"remote-psi/runtime-go/snapshot"
)

func main() {
	src := flag.String("srcfile", "", "source file (required)")
	out := flag.String("out", "", "snapshot output dir (required)")
	doc := flag.Uint64("document", 96001, "document id")
	snap := flag.Uint64("snapshot", 96001, "snapshot id")
	ver := flag.Uint64("version", 1, "document version")
	flag.Parse()

	if *out == "" || *src == "" {
		fmt.Fprintln(os.Stderr, "-out and -srcfile are required")
		os.Exit(2)
	}
	b, err := os.ReadFile(*src)
	if err != nil {
		fmt.Fprintln(os.Stderr, "read:", err)
		os.Exit(1)
	}
	text := strings.TrimRight(string(b), "\n")
	data, err := simplelang.BuildSnapshotBytes(text, *snap, *doc, *ver)
	if err != nil {
		fmt.Fprintln(os.Stderr, "build:", err)
		os.Exit(1)
	}
	if err := os.MkdirAll(*out, 0o755); err != nil {
		fmt.Fprintln(os.Stderr, "mkdir:", err)
		os.Exit(1)
	}
	if _, err := snapshot.PublishAtomic(*out, *snap, data); err != nil {
		fmt.Fprintln(os.Stderr, "publish:", err)
		os.Exit(1)
	}
	h, _ := snapshot.DecodeHeader(data)
	fmt.Printf("snapshot=%d nodes=%d\n", *snap, h.NodeTableCount)
}
