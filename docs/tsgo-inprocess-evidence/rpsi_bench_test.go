package api

import (
	"context"
	"fmt"
	"testing"

	"github.com/microsoft/typescript-go/internal/ast"
	"github.com/microsoft/typescript-go/internal/core"
	"github.com/microsoft/typescript-go/internal/parser"
	"github.com/microsoft/typescript-go/internal/testutil/projecttestutil"
)

const benchFile = "/home/projects/p/src/index.ts"

const benchContent = `function add(a: number, b: number): number { return a + b; }
const wrong: string = add(1, 2);
unknownFunc(wrong);
wrong.
`
const benchFiles = `{"compilerOptions":{"strict":true}}`

// setup 构造进程内 Session（无子进程/LSP/stdio），返回 session、snapshot、project。
func setupBench(b *testing.B) (*Session, SnapshotID, ProjectID, func()) {
	b.Helper()
	files := map[string]any{"/home/projects/p/tsconfig.json": benchFiles, benchFile: benchContent}
	ps, _ := projecttestutil.Setup(files)
	s := NewSession(ps, nil)
	ctx := context.Background()
	snapResp, err := s.handleUpdateSnapshot(ctx, &UpdateSnapshotParams{
		OpenFiles: []DocumentIdentifier{{FileName: benchFile}},
	})
	if err != nil { b.Fatal(err) }
	proj, err := s.handleGetDefaultProjectForFile(ctx, &GetDefaultProjectForFileParams{
		Snapshot: snapResp.Snapshot, File: DocumentIdentifier{FileName: benchFile},
	})
	if err != nil { b.Fatal(err) }
	return s, snapResp.Snapshot, proj.Id, func() { s.Close(); ps.Close() }
}

// A. 冷启动：Setup + NewSession + updateSnapshot + 首个诊断（进程内，无子进程）
func BenchmarkColdStartInProcess(b *testing.B) {
	for i := 0; i < b.N; i++ {
		b.StopTimer()
		files := map[string]any{"/home/projects/p/tsconfig.json": benchFiles, benchFile: benchContent}
		b.StartTimer()
		ps, _ := projecttestutil.Setup(files)
		s := NewSession(ps, nil)
		ctx := context.Background()
		sr, _ := s.handleUpdateSnapshot(ctx, &UpdateSnapshotParams{OpenFiles: []DocumentIdentifier{{FileName: benchFile}}})
		_, _ = s.handleGetSemanticDiagnostics(ctx,  &GetDiagnosticsParams{Snapshot: sr.Snapshot, Files: []DocumentIdentifier{{FileName: benchFile}}})
		b.StopTimer()
		s.Close(); ps.Close()
	}
}

// B. typed 调用（去 JSON）：纯引擎诊断开销
func BenchmarkTypedDiagnostics(b *testing.B) {
	s, snap, proj, done := setupBench(b)
	defer done()
	ctx := context.Background()
	params := &GetDiagnosticsParams{Snapshot: snap, Project: proj, Files: []DocumentIdentifier{{FileName: benchFile}}}
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, err := s.handleGetSemanticDiagnostics(ctx, params); err != nil { b.Fatal(err) }
	}
}

// C. typed 补全（去 JSON）
func BenchmarkTypedCompletion(b *testing.B) {
	s, snap, proj, done := setupBench(b)
	defer done()
	ctx := context.Background()
	params := &GetCompletionsAtPositionParams{
		Snapshot: snap, Project: proj, File: DocumentIdentifier{FileName: benchFile},
		Position: uint32(len(benchContent)),
	}
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, err := s.handleGetCompletionsAtPosition(ctx, params); err != nil { b.Fatal(err) }
	}
}

// D. 公开 HandleRequest(JSON)：序列化 + 分派 + 引擎
func BenchmarkHandleRequestDiagnostics(b *testing.B) {
	s, snap, proj, done := setupBench(b)
	defer done()
	ctx := context.Background()
	payload := []byte(fmt.Sprintf(`{"snapshot":%d,"project":%q,"files":[%q]}`, snap, proj, benchFile))
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, err := s.HandleRequest(ctx, string(MethodGetSemanticDiagnostics), payload); err != nil { b.Fatal(err) }
	}
}

// E. 纯 parser 基线：只做词法/语法解析，不含 project/snapshot/checker
func BenchmarkParseOnly(b *testing.B) {
	opts := ast.SourceFileParseOptions{FileName: benchFile}
	for i := 0; i < b.N; i++ {
		_ = parser.ParseSourceFile(opts, benchContent, core.ScriptKindTS)
	}
}

// F. 换代诊断：InvalidateAll 强制丢弃缓存并重建 program + 诊断（编辑闭环上界）。
func BenchmarkInvalidateAndDiagnose(b *testing.B) {
	files := map[string]any{"/home/projects/p/tsconfig.json": benchFiles, benchFile: benchContent}
	ps, _ := projecttestutil.Setup(files)
	s := NewSession(ps, nil)
	defer s.Close()
	defer ps.Close()
	ctx := context.Background()
	sr, err := s.handleUpdateSnapshot(ctx, &UpdateSnapshotParams{OpenFiles: []DocumentIdentifier{{FileName: benchFile}}})
	if err != nil { b.Fatal(err) }
	_ = sr
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		sr2, err := s.handleUpdateSnapshot(ctx, &UpdateSnapshotParams{
			OpenFiles:   []DocumentIdentifier{{FileName: benchFile}},
			FileChanges: &APIFileChanges{InvalidateAll: true},
		})
		if err != nil { b.Fatal(err) }
		_, _ = s.handleGetSemanticDiagnostics(ctx, &GetDiagnosticsParams{Snapshot: sr2.Snapshot, Files: []DocumentIdentifier{{FileName: benchFile}}})
	}
}

// G. 大文件（约 1 万行）换代+诊断：检验规模下的进程内引擎开销。
func BenchmarkLargeFileDiagnose(b *testing.B) {
	big := "// large file\n"
	for i := 0; i < 4000; i++ {
		big += fmt.Sprintf("function f%d(a: number): number { return a + %d; }\nconst v%d: string = f%d(1);\n", i, i, i, i)
	}
	const bigFile = "/home/projects/p/src/big.ts"
	files := map[string]any{"/home/projects/p/tsconfig.json": benchFiles, bigFile: big}
	ps, _ := projecttestutil.Setup(files)
	s := NewSession(ps, nil)
	defer s.Close()
	defer ps.Close()
	ctx := context.Background()
	sr, err := s.handleUpdateSnapshot(ctx, &UpdateSnapshotParams{OpenFiles: []DocumentIdentifier{{FileName: bigFile}}})
	if err != nil { b.Fatal(err) }
	_, _ = s.handleGetSemanticDiagnostics(ctx, &GetDiagnosticsParams{Snapshot: sr.Snapshot, Files: []DocumentIdentifier{{FileName: bigFile}}})
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		sr2, err := s.handleUpdateSnapshot(ctx, &UpdateSnapshotParams{
			OpenFiles:   []DocumentIdentifier{{FileName: bigFile}},
			FileChanges: &APIFileChanges{InvalidateAll: true},
		})
		if err != nil { b.Fatal(err) }
		_, _ = s.handleGetSemanticDiagnostics(ctx, &GetDiagnosticsParams{Snapshot: sr2.Snapshot, Files: []DocumentIdentifier{{FileName: bigFile}}})
	}
}

// H. 大文件纯 parser 基线
func BenchmarkLargeFileParseOnly(b *testing.B) {
	big := "// large file\n"
	for i := 0; i < 4000; i++ {
		big += fmt.Sprintf("function f%d(a: number): number { return a + %d; }\nconst v%d: string = f%d(1);\n", i, i, i, i)
	}
	opts := ast.SourceFileParseOptions{FileName: "/home/projects/p/src/big.ts"}
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		_ = parser.ParseSourceFile(opts, big, core.ScriptKindTS)
	}
}
