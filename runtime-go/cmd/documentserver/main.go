// documentserver 是 Phase 6 文档增量同步的语言服务进程（独立进程）。
//
// 它维护每个 document 的权威文本 + version，接收 CHANGE_DOCUMENT(edits[])：
//  1. Go 侧用 UTF-16->UTF-8 映射应用 TextEdit（与 Java 原生 UTF-16 应用双向校验）。
//  2. 重解析生成新逻辑树；nodeId 由结构路径稳定复用。
//  3. 构建新 Snapshot 并原子发布；version/snapshotId 递增。
//  4. 响应携带新文本长度、版本号、nodeId 复用统计、快照路径。
//
// 控制通道：line-oriented JSON over stdin/stdout。
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"strings"

	"remote-psi/runtime-go/document"
	"remote-psi/runtime-go/snapshot"
	"remote-psi/runtime-go/tree"
)

type editJSON struct {
	StartUtf16  uint32 `json:"startUtf16"`
	EndUtf16    uint32 `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

type command struct {
	Op         string      `json:"op"`
	SessionID  uint64      `json:"sessionId"`
	DocumentID uint64      `json:"documentId"`
	TreeID     uint64      `json:"treeId"`
	Version    uint64      `json:"version"`
	SnapshotID uint64      `json:"snapshotId"`
	Source     string      `json:"source"`
	Edits      []editJSON  `json:"edits"`
	Dir        string      `json:"dir"`
}

type response struct {
	OK           bool     `json:"ok"`
	Error        string   `json:"error,omitempty"`
	Version      uint64   `json:"version,omitempty"`
	SnapshotID   uint64   `json:"snapshotId,omitempty"`
	SnapshotPath string   `json:"snapshotPath,omitempty"`
	SourceUtf8   uint32   `json:"sourceUtf8Bytes,omitempty"`
	SourceUtf16  uint32   `json:"sourceUtf16Length,omitempty"`
	NodeCount    uint64   `json:"nodeCount,omitempty"`
	Reused       int      `json:"reused,omitempty"`
	Added        int      `json:"added,omitempty"`
	Removed      int      `json:"removed,omitempty"`
	SourceText   string   `json:"sourceText,omitempty"`
}

// documentSession 是单一 document 的权威状态。
type documentSession struct {
	source     string
	version    uint64
	treeID     uint64
	snapshotID uint64
	idSet      map[uint64]bool
}

func main() {
	docs := make(map[uint64]*documentSession)
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 16*1024*1024)
	out := bufio.NewWriter(os.Stdout)
	defer out.Flush()

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" { continue }
		var c command
		if err := json.Unmarshal([]byte(line), &c); err != nil {
			write(out, response{OK: false, Error: "bad json: " + err.Error()})
			continue
		}
		write(out, dispatch(docs, &c))
		if c.Op == "SHUTDOWN" { break }
	}
	if err := scanner.Err(); err != nil {
		fmt.Fprintln(os.Stderr, "scanner:", err)
	}
}

func dispatch(docs map[uint64]*documentSession, c *command) response {
	switch c.Op {
	case "OPEN_DOCUMENT":
		parsed := tree.Parse(c.Source)
		docs[c.DocumentID] = &documentSession{
			source: c.Source, version: c.Version, treeID: c.TreeID,
			snapshotID: c.SnapshotID, idSet: parsed.IDSet(),
		}
		return response{OK: true, Version: c.Version, SnapshotID: c.SnapshotID,
			SourceUtf8: uint32(len(c.Source)), SourceUtf16: uint32(document.Utf16Length(c.Source)),
			NodeCount: uint64(len(parsed.Nodes))}

	case "CHANGE_DOCUMENT":
		d := docs[c.DocumentID]
		if d == nil { return response{OK: false, Error: "document not open"} }
		if c.Version <= d.version {
			return response{OK: false, Error: fmt.Sprintf("non-monotonic version %d <= %d", c.Version, d.version)}
		}
		// 1. 应用 TextEdit（UTF-16 -> UTF-8）
		edits := make([]document.TextEdit, 0, len(c.Edits))
		for _, e := range c.Edits {
			edits = append(edits, document.TextEdit{
				StartUtf16: e.StartUtf16, EndUtf16: e.EndUtf16, Replacement: e.Replacement,
			})
		}
		newSource, err := document.ApplyTextEdits(d.source, edits)
		if err != nil { return response{OK: false, Error: "apply edits: " + err.Error()} }

		// 2. 重解析 + nodeId 复用统计
		parsed := tree.Parse(newSource)
		newIDs := parsed.IDSet()
		reused, added := 0, 0
		for id := range newIDs {
			if d.idSet[id] { reused++ } else { added++ }
		}
		removed := 0
		for id := range d.idSet {
			if !newIDs[id] { removed++ }
		}

		// 3. 构建 + 原子发布新 Snapshot
		lnodes := make([]snapshot.LogicalNode, 0, len(parsed.Nodes))
		for _, n := range parsed.Nodes {
			lnodes = append(lnodes, snapshot.LogicalNode{
				NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags,
				ParentID: n.ParentID, Name: n.Name,
				StartByte: n.StartByte, EndByte: n.EndByte,
			})
		}
		newSnapID := d.snapshotID + 1
		data, err := snapshot.Build(&snapshot.BuilderInput{
			SessionID: c.SessionID, DocumentID: c.DocumentID, TreeID: d.treeID,
			SnapshotID: newSnapID, DocumentVersion: c.Version,
			SourceText: newSource, Nodes: lnodes,
		})
		if err != nil { return response{OK: false, Error: "build: " + err.Error()} }
		if err := snapshot.SanityCheck(data); err != nil {
			return response{OK: false, Error: "sanity: " + err.Error()}
		}
		path, err := snapshot.PublishAtomic(c.Dir, newSnapID, data)
		if err != nil { return response{OK: false, Error: "publish: " + err.Error()} }

		// 4. 提交状态
		d.source, d.version, d.snapshotID, d.idSet = newSource, c.Version, newSnapID, newIDs
		return response{OK: true, Version: d.version, SnapshotID: newSnapID,
			SnapshotPath: path, SourceUtf8: uint32(len(newSource)),
			SourceUtf16: uint32(document.Utf16Length(newSource)),
			NodeCount: uint64(len(parsed.Nodes)), Reused: reused, Added: added, Removed: removed,
			SourceText: newSource}

	case "QUERY_DOCUMENT":
		d := docs[c.DocumentID]
		if d == nil { return response{OK: false, Error: "document not open"} }
		return response{OK: true, Version: d.version, SnapshotID: d.snapshotID,
			SourceUtf8: uint32(len(d.source)), SourceUtf16: uint32(document.Utf16Length(d.source)),
			NodeCount: uint64(len(d.idSet)), SourceText: d.source}

	case "SHUTDOWN":
		return response{OK: true}

	default:
		return response{OK: false, Error: "unknown op: " + c.Op}
	}
}

func write(w *bufio.Writer, r response) {
	b, _ := json.Marshal(r)
	_, _ = w.Write(b)
	_ = w.WriteByte('\n')
	_ = w.Flush()
}
