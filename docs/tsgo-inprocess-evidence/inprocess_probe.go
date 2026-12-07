// inprocess-probe 证明：fork tsgo 后可在同一 Go 进程内直接调用 TS 引擎，
// 不启动任何 LSP/tsc 子进程、不使用 stdio/网络，即可得到真实诊断与补全。
package main

import (
	"context"
	"fmt"
	"os"

	"github.com/microsoft/typescript-go/internal/api"
	"github.com/microsoft/typescript-go/internal/testutil/projecttestutil"
)

func main() {
	const fileName = "/home/projects/p/src/index.ts"
	// 故意制造类型错误（TS2322 / TS2304），再留一个补全点。
	const content = "function add(a: number, b: number): number { return a + b; }\nconst wrong: string = add(1, 2);\nunknownFunc(wrong);\nwrong.\n"

	files := map[string]any{
		"/home/projects/p/tsconfig.json": `{"compilerOptions":{"strict":true}}`,
		fileName:                         content,
	}

	// 纯进程内构造：内存 FS + mock client，无子进程、无 LSP、无 stdio。
	projectSession, _ := projecttestutil.Setup(files)
	defer projectSession.Close()
	session := api.NewSession(projectSession, nil)
	defer session.Close()

	ctx := context.Background()
	call := func(method string, params string) any {
		r, err := session.HandleRequest(ctx, method, []byte(params))
		if err != nil {
			fmt.Fprintf(os.Stderr, "[ERR] %s: %v\n", method, err)
			os.Exit(1)
		}
		return r
	}

	_ = call("initialize", `null`)

	// 1) updateSnapshot：打开 TS 文件（等价 LSP didOpen，但纯函数调用）
	snapResp := call("updateSnapshot", fmt.Sprintf(`{"openFiles":[%q]}`, fileName)).(*api.UpdateSnapshotResponse)
	fmt.Printf("[OK] updateSnapshot: snapshot=%d projects=%d\n", snapResp.Snapshot, len(snapResp.Projects))

	// 2) getDefaultProjectForFile
	projResp := call("getDefaultProjectForFile", fmt.Sprintf(`{"snapshot":%d,"file":%q}`, snapResp.Snapshot, fileName)).(*api.ProjectResponse)
	fmt.Printf("[OK] project=%s\n", projResp.Id)

	// 3) getSemanticDiagnostics：真实语义诊断
	diagResp := call("getSemanticDiagnostics", fmt.Sprintf(`{"snapshot":%d,"project":%q,"files":[%q]}`, snapResp.Snapshot, projResp.Id, fileName)).([]*api.DiagnosticResponse)
	fmt.Printf("[OK] semantic diagnostics: %d 条\n", len(diagResp))
	for _, d := range diagResp {
		fmt.Printf("     TS%d @%d-%d: %s\n", d.Code, d.Pos, d.End, d.Text)
	}

	// 4) getCompletionsAtPosition：在 `sum.` 之后补全（ASCII，UTF-16 offset = 字节长度）
	pos := len(content)
	compResp := call("getCompletionsAtPosition", fmt.Sprintf(`{"snapshot":%d,"project":%q,"file":%q,"position":%d}`, snapResp.Snapshot, projResp.Id, fileName, pos)).(*api.CompletionInfoResponse)
	fmt.Printf("[OK] completions: %d 条\n", len(compResp.Entries))
	shown := 0
	for _, e := range compResp.Entries {
		if shown >= 6 { break }
		fmt.Printf("     %s\n", e.Name)
		shown++
	}

	fmt.Println("=== 进程内直调成功：无 LSP 子进程、无 stdio、无网络 ===")
}
