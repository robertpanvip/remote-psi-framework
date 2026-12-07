// lifecycleserver 是生命周期控制通道的独立进程（模拟语言服务侧的控制面）。
//
// 通过 stdin 逐行读取 JSON 命令、stdout 逐行输出 JSON 响应。这是 Phase 7
// 本地 TCP 控制通道的轻量雏形：此处先验证控制消息语义（ACQUIRE/RELEASE/
// HEARTBEAT/PUBLISH/TICK/RECLAIM），不涉及语义 RPC。
//
// 启动即执行崩溃恢复：清理快照目录中残留的 .tmp 孤儿，保留已发布 .bin。
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"strings"

	"remote-psi/runtime-go/lifecycle"
)

type command struct {
	Op         string `json:"op"`
	SessionID  uint64 `json:"sessionId"`
	DocumentID uint64 `json:"documentId"`
	TreeID     uint64 `json:"treeId"`
	SnapshotID uint64 `json:"snapshotId"`
	Version    uint64 `json:"version"`
	Path       string `json:"path"`
	Dir        string `json:"dir"`
	Timeout    int64  `json:"timeout"`
}

type response struct {
	OK       bool                    `json:"ok"`
	Error    string                  `json:"error,omitempty"`
	Clock    int64                   `json:"clock,omitempty"`
	Accepted *bool                   `json:"accepted,omitempty"`
	Snapshots []lifecycle.SnapshotMeta `json:"snapshots,omitempty"`
	Sessions  []lifecycle.SessionMeta  `json:"sessions,omitempty"`
	Expired   []uint64                `json:"expired,omitempty"`
	Reclaimed []uint64                `json:"reclaimed,omitempty"`
	Removed   []string                `json:"removed,omitempty"`
	Current   uint64                  `json:"current,omitempty"`
}

func main() {
	timeout := lifecycle.DefaultLeaseTimeoutTicks
	reg := lifecycle.NewRegistry(timeout)
	scanner := bufio.NewScanner(os.Stdin)
	// 控制命令行可能较长（路径），放宽 buffer
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)
	out := bufio.NewWriter(os.Stdout)
	defer out.Flush()

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var cmd command
		if err := json.Unmarshal([]byte(line), &cmd); err != nil {
			write(out, response{OK: false, Error: "bad json: " + err.Error()})
			continue
		}
		resp := dispatch(reg, &cmd)
		write(out, resp)
		if cmd.Op == "SHUTDOWN" {
			break
		}
	}
	if err := scanner.Err(); err != nil {
		fmt.Fprintln(os.Stderr, "scanner:", err)
	}
}

func dispatch(reg *lifecycle.Registry, c *command) response {
	switch c.Op {
	case "REGISTER_SESSION":
		reg.RegisterSession(c.SessionID)
		return response{OK: true, Clock: reg.Clock()}
	case "HEARTBEAT":
		reg.Heartbeat(c.SessionID)
		return response{OK: true, Clock: reg.Clock()}
	case "TICK":
		return response{OK: true, Clock: reg.Tick()}
	case "PUBLISH":
		ok, err := reg.Publish(c.SessionID, c.DocumentID, c.TreeID, c.SnapshotID, c.Version, c.Path)
		if err != nil {
			return response{OK: false, Error: err.Error(), Accepted: &ok, Clock: reg.Clock()}
		}
		return response{OK: true, Accepted: &ok, Clock: reg.Clock()}
	case "ACQUIRE":
		if err := reg.Acquire(c.SessionID, c.SnapshotID); err != nil {
			return response{OK: false, Error: err.Error(), Clock: reg.Clock()}
		}
		return response{OK: true, Clock: reg.Clock()}
	case "RELEASE":
		if err := reg.Release(c.SessionID, c.SnapshotID); err != nil {
			return response{OK: false, Error: err.Error(), Clock: reg.Clock()}
		}
		return response{OK: true, Clock: reg.Clock()}
	case "RECLAIM_EXPIRED":
		expired := reg.ReclaimExpired()
		return response{OK: true, Expired: expired, Reclaimed: reg.Reclaimed(), Clock: reg.Clock()}
	case "CLEANUP_ORPHANS":
		removed, err := lifecycle.CleanupOrphans(c.Dir)
		if err != nil {
			return response{OK: false, Error: err.Error(), Clock: reg.Clock()}
		}
		return response{OK: true, Removed: removed, Clock: reg.Clock()}
	case "QUERY":
		cur, _ := reg.CurrentSnapshot(c.DocumentID)
		return response{
			OK: true, Clock: reg.Clock(), Current: cur,
			Snapshots: reg.SnapshotsView(), Sessions: reg.SessionsView(),
			Reclaimed: reg.Reclaimed(),
		}
	case "SHUTDOWN":
		return response{OK: true, Clock: reg.Clock()}
	default:
		return response{OK: false, Error: "unknown op: " + c.Op, Clock: reg.Clock()}
	}
}

func write(w *bufio.Writer, r response) {
	b, _ := json.Marshal(r)
	_, _ = w.Write(b)
	_ = w.WriteByte('\n')
	_ = w.Flush()
}
