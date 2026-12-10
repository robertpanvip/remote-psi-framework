package gx

import (
	"runtime"
	"strings"
	"testing"
)

const stdNavGxSrc = `package main

import "fmt"

pub func Greet(name string) string {
	return fmt.Sprintf("Hello, %s", name)
}

func main() {
	fmt.Println(Greet("World"))
}
`

const stdNavURI = "file:///gx/stdnav_test.gx"

func openStdNavService(t *testing.T) *Service {
	t.Helper()
	svc := NewService(t.TempDir())
	res, err := svc.OpenDocument(stdNavURI, stdNavGxSrc, 1, 9001, 9101)
	if err != nil || res == nil {
		t.Fatalf("OpenDocument: %v res=%v", err, res)
	}
	return svc
}

// test 坐标：fmt.Sprintf 在行 5（0 基），fmt.Println 在行 9。
func stdNavCol(t *testing.T, line int, token string) int {
	t.Helper()
	lines := strings.Split(stdNavGxSrc, "\n")
	if line >= len(lines) {
		t.Fatalf("line %d out of range", line)
	}
	idx := strings.Index(lines[line], token)
	if idx < 0 {
		t.Fatalf("%q not in line %d: %q", token, line, lines[line])
	}
	return idx
}

// Hover（位置路径，IDE 实际使用）对 std 包函数返回真实签名。
func TestServiceStdHoverByPosition(t *testing.T) {
	if runtime.GOROOT() == "" {
		t.Skip("无 GOROOT")
	}
	svc := openStdNavService(t)
	col := stdNavCol(t, 5, "Sprintf") + 3
	h, err := svc.Hover(stdNavURI, 5, col)
	if err != nil || h == nil {
		t.Fatalf("Hover: err=%v h=%v", err, h)
	}
	if !strings.Contains(h.TypeText, "func(format string, a ...any) string") {
		t.Fatalf("TypeText 应含 fmt.Sprintf 真实签名，得到 %q", h.TypeText)
	}
	if !strings.Contains(h.Doc, "Sprintf") || !strings.Contains(h.Doc, "func(format") {
		t.Fatalf("Doc 应是可展示的 markdown，得到 %q", h.Doc)
	}
}

// HoverNodeID（byId 路径）对 std 包函数返回真实签名。
func TestServiceStdHoverByNodeID(t *testing.T) {
	if runtime.GOROOT() == "" {
		t.Skip("无 GOROOT")
	}
	svc := openStdNavService(t)
	d, _ := svc.getDoc(stdNavURI)
	off := strings.Index(stdNavGxSrc, "Sprintf")
	n := d.ast.NodeAtOffset(off)
	if n == nil {
		t.Fatal("未找到 Sprintf 节点")
	}
	h, err := svc.HoverNodeID(stdNavURI, uint64(n.ID))
	if err != nil || h == nil {
		t.Fatalf("HoverNodeID: err=%v h=%v", err, h)
	}
	if !strings.Contains(h.TypeText, "func(format string, a ...any) string") {
		t.Fatalf("TypeText = %q", h.TypeText)
	}
}

// DefinitionCrossFile 对 std 包函数返回 GOROOT 真实 file:// URI + 行列。
func TestServiceStdDefinitionCrossFile(t *testing.T) {
	if runtime.GOROOT() == "" {
		t.Skip("无 GOROOT")
	}
	svc := openStdNavService(t)
	col := stdNavCol(t, 5, "Sprintf") + 3
	def, err := svc.DefinitionCrossFile(stdNavURI, 5, col)
	if err != nil || def == nil {
		t.Fatalf("DefinitionCrossFile: err=%v def=%v", err, def)
	}
	if !strings.HasPrefix(def.URI, "file://") || !strings.Contains(def.URI, "/fmt/print.go") {
		t.Fatalf("URI 应指向 GOROOT fmt/print.go，得到 %q", def.URI)
	}
	if def.Name != "Sprintf" {
		t.Fatalf("Name = %q, want Sprintf", def.Name)
	}
	if def.Line < 0 || def.Col < 0 {
		t.Fatalf("Line/Col 无效: %+v", def)
	}
}

// 用户包内符号 Greet 不应触发 std 回退（Definition 仍走 workspace）。
func TestServiceUserSymbolNoStdFallback(t *testing.T) {
	svc := openStdNavService(t)
	col := stdNavCol(t, 9, "Greet") + 2
	h, _ := svc.Hover(stdNavURI, 9, col)
	if h != nil && strings.Contains(h.TypeText, "a ...any") {
		t.Fatalf("用户符号不应返回 std 签名: %+v", h)
	}
}
