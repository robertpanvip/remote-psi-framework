// Package tsgo 提供 TypeScript 7 / tsgo 语言服务的桥接层。
//
// 架构边界（重要）：
//   - IDEA 侧只消费 PSI，不直接接触 LSP。
//   - LSP 只存在于本 Go 后端进程内部：本包作为 tsc/tsgo LSP 的客户端，
//     把编辑器语义（诊断/定义/引用/重命名/补全）翻译成 Snapshot + 语义 RPC。
//   - 对外仍然只有两个程序：IDEA 插件 + 本 Go 服务；tsc/tsgo 是本服务拉起的子进程。
package tsgo

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os/exec"
	"sync"
	"time"
)

// LspClient 是最小可用的 LSP stdio 客户端。
// 只实现本桥接层需要的 JSON-RPC 消息形态，不追求通用 LSP 库。
type LspClient struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	stdout *bufio.Reader

	mu       sync.Mutex
	nextID   int64
	pending  map[string]chan *lspMessage
	writeMu  sync.Mutex
	closed   bool
	startErr error
}

type lspMessage struct {
	ID      *lspID           `json:"id,omitempty"`
	Method  string           `json:"method,omitempty"`
	Result  json.RawMessage  `json:"result,omitempty"`
	Error   *lspError        `json:"error,omitempty"`
	Params  json.RawMessage  `json:"params,omitempty"`
	JSONRPC string           `json:"jsonrpc,omitempty"`
}

// lspID 兼容 LSP 服务器可能返回的数字或字符串 id（tsgo/tsc 会用 "ts1" 这类 id）。
type lspID struct {
	Raw   json.RawMessage `json:"-"`
	Num   int64           `json:"-"`
	Str   string          `json:"-"`
	IsNum bool            `json:"-"`
}

func (id *lspID) UnmarshalJSON(b []byte) error {
	if len(b) == 0 || string(b) == "null" {
		return nil
	}
	if b[0] == '"' {
		var s string
		if err := json.Unmarshal(b, &s); err != nil {
			return err
		}
		id.Str = s
		id.Raw = append([]byte(nil), b...)
		id.IsNum = false
		return nil
	}
	var n int64
	if err := json.Unmarshal(b, &n); err != nil {
		return err
	}
	id.Num = n
	id.Raw = append([]byte(nil), b...)
	id.IsNum = true
	return nil
}

func (id lspID) MarshalJSON() ([]byte, error) {
	if id.Raw != nil {
		return append([]byte(nil), id.Raw...), nil
	}
	if id.IsNum {
		return json.Marshal(id.Num)
	}
	return json.Marshal(id.Str)
}

func (id lspID) key() string {
	return string(id.Raw)
}

type lspError struct {
	Code    int             `json:"code,omitempty"`
	Message string          `json:"message,omitempty"`
	Data    json.RawMessage `json:"data,omitempty"`
}

// LspStartError 是启动 tsc/tsgo LSP 失败的错误。
type LspStartError struct{ Msg string }

func (e LspStartError) Error() string { return e.Msg }

// NewLspClient 启动指定二进制的 LSP（--lsp --stdio）。
func NewLspClient(binary string, args ...string) (*LspClient, error) {
	full := append([]string{"--lsp", "--stdio"}, args...)
	c := &LspClient{
		cmd:     exec.Command(binary, full...),
		pending: make(map[string]chan *lspMessage),
	}
	c.cmd.Stderr = io.Discard
	in, err := c.cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	out, err := c.cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := c.cmd.Start(); err != nil {
		return nil, LspStartError{Msg: "start " + binary + ": " + err.Error()}
	}
	c.stdin = in
	c.stdout = bufio.NewReaderSize(out, 64*1024)
	go c.readLoop()
	return c, nil
}

func (c *LspClient) readLoop() {
	for {
		msg, err := readFrame(c.stdout)
		if err != nil {
			c.mu.Lock()
			c.closed = true
			for _, ch := range c.pending {
				close(ch)
			}
			c.pending = map[string]chan *lspMessage{}
			c.mu.Unlock()
			_ = c.cmd.Wait()
			return
		}
		c.handleMessage(msg)
	}
}

// readFrame 解析 Content-Length 头 + JSON body。
func readFrame(r *bufio.Reader) (*lspMessage, error) {
	var contentLength int
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return nil, err
		}
		trimmed := len(line)
		for trimmed > 0 && (line[trimmed-1] == '\n' || line[trimmed-1] == '\r') {
			trimmed--
		}
		if trimmed == 0 {
			if contentLength == 0 {
				continue // 头与 body 之间可能有空白
			}
			break
		}
		var key, val string
		idx := -1
		for i := 0; i < trimmed; i++ {
			if line[i] == ':' {
				idx = i
				break
			}
		}
		if idx < 0 {
			continue
		}
		key = line[:idx]
		val = line[idx+1:trimmed]
		if key == "Content-Length" {
			_, err := fmt.Sscanf(val, "%d", &contentLength)
			if err != nil {
				return nil, fmt.Errorf("bad Content-Length %q: %w", val, err)
			}
		}
	}
	if contentLength <= 0 {
		return nil, errors.New("missing Content-Length")
	}
	body := make([]byte, contentLength)
	if _, err := io.ReadFull(r, body); err != nil {
		return nil, err
	}
	var m lspMessage
	if err := json.Unmarshal(body, &m); err != nil {
		return nil, fmt.Errorf("bad lsp json: %w", err)
	}
	return &m, nil
}

func (c *LspClient) handleMessage(m *lspMessage) {
	// server -> client request：回应 null，避免语言服务等待。
	if m.ID != nil && m.Method != "" {
		resp := map[string]any{"jsonrpc": "2.0", "id": *m.ID, "result": nil}
		_ = c.sendRaw(resp)
		return
	}
	if m.ID == nil {
		return // 通知消息本层不处理，由上层用 Call 拉取诊断
	}
	c.mu.Lock()
	ch, ok := c.pending[m.ID.key()]
	if ok {
		delete(c.pending, m.ID.key())
	}
	c.mu.Unlock()
	if ok {
		ch <- m
		close(ch)
	}
}

func (c *LspClient) sendRaw(obj any) error {
	b, err := json.Marshal(obj)
	if err != nil {
		return err
	}
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	_, err = c.stdin.Write([]byte(fmt.Sprintf("Content-Length: %d\r\n\r\n", len(b))))
	if err != nil {
		return err
	}
	_, err = c.stdin.Write(b)
	if err != nil {
		return err
	}
	return nil
}

// Notify 发送 JSON-RPC 通知。
func (c *LspClient) Notify(method string, params any) error {
	return c.sendRaw(map[string]any{"jsonrpc": "2.0", "method": method, "params": params})
}

// Call 发送 JSON-RPC 请求并等待响应。
func (c *LspClient) Call(method string, params any, timeout time.Duration) (json.RawMessage, error) {
	c.mu.Lock()
	if c.closed {
		c.mu.Unlock()
		return nil, errors.New("lsp client closed")
	}
	c.nextID++
	reqID := lspID{Num: c.nextID, IsNum: true}
	rawID, _ := json.Marshal(reqID)
	reqID.Raw = rawID
	key := reqID.key()
	ch := make(chan *lspMessage, 1)
	c.pending[key] = ch
	c.mu.Unlock()

	if err := c.sendRaw(map[string]any{"jsonrpc": "2.0", "id": reqID, "method": method, "params": params}); err != nil {
		c.mu.Lock()
		delete(c.pending, key)
		c.mu.Unlock()
		return nil, err
	}
	select {
	case m, ok := <-ch:
		if !ok || m == nil {
			return nil, errors.New("lsp closed before response")
		}
		if m.Error != nil {
			return nil, fmt.Errorf("lsp %s error %d: %s", method, m.Error.Code, m.Error.Message)
		}
		return m.Result, nil
	case <-time.After(timeout):
		c.mu.Lock()
		delete(c.pending, key)
		c.mu.Unlock()
		return nil, fmt.Errorf("lsp %s timeout", method)
	}
}

// Close 终止 tsc/tsgo 子进程。
func (c *LspClient) Close() error {
	_ = c.stdin.Close()
	_ = c.cmd.Process.Kill()
	_ = c.cmd.Wait()
	return nil
}
