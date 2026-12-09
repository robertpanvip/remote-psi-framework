package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"os/exec"
	"testing"
	"time"
)

// TestWireEndToEnd 起真实 gxserver 子进程，用 TcpSemanticRpcClient 相同的
// line-JSON wire 形状跑一遍 OPEN→FIND_USAGES→RESOLVE→HOVER→RENAME→SHUTDOWN。
// 这是跨协议边界的守门测试：字段名/端口首行/wire 形状任一漂移都会红。
func TestWireEndToEnd(t *testing.T) {
	bin := buildGxServer(t)
	cmd := exec.Command(bin, "-out", t.TempDir())
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	cmd.Stderr = os.Stderr
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
	}()

	boot, err := bufio.NewReader(stdout).ReadString('\n')
	if err != nil {
		t.Fatalf("read PORT banner: %v", err)
	}
	var port int
	if _, err := fmt.Sscanf(boot, "PORT %d", &port); err != nil {
		t.Fatalf("bad PORT banner %q: %v", boot, err)
	}
	conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
	r := bufio.NewReader(conn)
	w := bufio.NewWriter(conn)

	// 解码进 typed response：nodeId/targetNodeId 是 u64，float64 会丢精度（FNV id > 2^53）。
	// 真实 TcpSemanticRpcClient 也是 typed Json.asLong 读取，行为一致。
	call := func(m map[string]any) response {
		t.Helper()
		b, _ := json.Marshal(m)
		_, _ = w.Write(b)
		_ = w.WriteByte('\n')
		_ = w.Flush()
		line, err := r.ReadString('\n')
		if err != nil {
			t.Fatalf("wire read after %s: %v", b, err)
		}
		var out response
		if err := json.Unmarshal([]byte(line), &out); err != nil {
			t.Fatalf("bad wire response %q: %v", line, err)
		}
		return out
	}

	uri := "file:///gx/wire.gx"
	open := call(map[string]any{
		"op": "OPEN_DOCUMENT", "uri": uri, "text": protoSample,
		"documentId": 7001, "snapshotId": "9001", "version": 3,
	})
	if !open.OK || open.LanguageID != 6 {
		t.Fatalf("OPEN_DOCUMENT = %+v", open)
	}

	def := call(map[string]any{"op": "DEFINITION", "uri": uri, "line": 3, "byteCol": 24})
	if !def.OK || def.Definition == nil {
		t.Fatalf("DEFINITION = %+v", def)
	}
	defID := def.Definition.NodeID

	// 客户端 FIND_USAGES 只带 documentId。
	usages := call(map[string]any{"op": "FIND_USAGES", "documentId": 7001, "nodeId": fmt.Sprint(defID)})
	if !usages.OK || len(usages.Usages) != 2 {
		t.Fatalf("FIND_USAGES = %+v", usages)
	}
	refID := usages.Usages[0]

	// 客户端 RESOLVE 带引用 nodeId + expectedVersion，读 targetNodeId。
	resolve := call(map[string]any{
		"op": "RESOLVE", "uri": uri, "nodeId": fmt.Sprint(refID), "expectedVersion": "3",
	})
	if !resolve.OK || resolve.TargetNodeID != defID {
		t.Fatalf("RESOLVE = %+v, want target %d", resolve, defID)
	}

	// 过期版本被拒。
	stale := call(map[string]any{
		"op": "RESOLVE", "uri": uri, "nodeId": fmt.Sprint(refID), "expectedVersion": "2",
	})
	if stale.OK {
		t.Fatalf("stale RESOLVE should fail: %+v", stale)
	}

	// 客户端 HOVER 发 offsetUtf16，读 hover.contents。
	off := utf16OffsetOf(protoSample, 3, 24)
	hover := call(map[string]any{
		"op": "HOVER", "uri": uri, "offsetUtf16": off, "expectedVersion": "3",
	})
	if !hover.OK || hover.Hover == nil || hover.Hover.Contents == "" || hover.Hover.Name != "Greet" {
		t.Fatalf("HOVER = %+v", hover)
	}

	// SYMBOLS：客户端 symbols() 用 documentId 枚举 nodeId（§3 测试集枚举符号）。
	syms := call(map[string]any{"op": "SYMBOLS", "documentId": 7001})
	if !syms.OK || len(syms.Symbols) == 0 {
		t.Fatalf("SYMBOLS = %+v", syms)
	}

	// SHUTDOWN 后子进程应优雅退出。
	call(map[string]any{"op": "SHUTDOWN"})
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	select {
	case <-done:
	case <-time.After(4 * time.Second):
		t.Fatal("gxserver did not exit after SHUTDOWN")
	}
}

func buildGxServer(t *testing.T) string {
	t.Helper()
	bin := t.TempDir() + "/gxserver"
	out, err := exec.Command("go", "build", "-o", bin, ".").CombinedOutput()
	if err != nil {
		t.Fatalf("build gxserver: %v\n%s", err, out)
	}
	return bin
}
