// Package document 实现 TextEdit 应用与文档增量同步（Phase 6）。
//
// IntelliJ Document 的 TextEdit 偏移是 UTF-16 code unit，而 SourceText 是 UTF-8。
// 本包负责把 UTF-16 区间精确映射到 UTF-8 字节区间并拼接，支持中文/emoji，
// 拒绝切分 surrogate pair、越界与重叠编辑。
package document

import (
	"fmt"
	"sort"
	"strings"
	"unicode/utf16"
)

// TextEdit 是一次文本替换：以 UTF-16 code unit 为区间单位（与 IntelliJ Document 一致）。
type TextEdit struct {
	StartUtf16 uint32 `json:"startUtf16"`
	EndUtf16   uint32 `json:"endUtf16"`
	Replacement string `json:"replacement"`
}

// utf16Layout 描述源码的 UTF-16 <-> UTF-8 偏移映射。
type utf16Layout struct {
	byteAtU16   []int  // byteAtU16[u] = 第 u 个 UTF-16 code unit 前的字节偏移；长度 utf16Len+1
	validBoundary []bool // validBoundary[u] = 该 code unit 边界是否是合法切分点
	utf16Len    int
	asciiOnly   bool // 纯 ASCII 时 byteAtU16[u]==u、所有边界合法，byteOffset 可 O(1) 直返
}

func decodeRuneAt(s string, i int) (rune, int) {
	c := s[i]
	switch {
	case c < 0x80:
		return rune(c), 1
	case c&0xE0 == 0xC0 && i+1 < len(s):
		return rune(c&0x1F)<<6 | rune(s[i+1]&0x3F), 2
	case c&0xF0 == 0xE0 && i+2 < len(s):
		return rune(c&0x0F)<<12 | rune(s[i+1]&0x3F)<<6 | rune(s[i+2]&0x3F), 3
	case c&0xF8 == 0xF0 && i+3 < len(s):
		return rune(c&0x07)<<18 | rune(s[i+1]&0x3F)<<12 | rune(s[i+2]&0x3F)<<6 | rune(s[i+3]&0x3F), 4
	default:
		return rune(c), 1
	}
}

func buildLayout(src string) *utf16Layout {
	units := 0
	asciiOnly := true
	for i := 0; i < len(src); {
		r, size := decodeRuneAt(src, i)
		if size > 1 || r > 0x7F { asciiOnly = false }
		if r > 0xFFFF { units += 2 } else { units++ }
		i += size
	}
	// 纯 ASCII：byteAtU16[u]==u、所有边界合法，无需分配两张 O(N) 表。
	if asciiOnly {
		return &utf16Layout{utf16Len: units, asciiOnly: true}
	}
	l := &utf16Layout{
		byteAtU16:     make([]int, units+1),
		validBoundary: make([]bool, units+1),
		utf16Len:      units,
	}
	l.validBoundary[0] = true
	cu := 0
	for i := 0; i < len(src); {
		r, size := decodeRuneAt(src, i)
		w := 1
		if r > 0xFFFF { w = 2 }
		l.byteAtU16[cu] = i
		for k := 1; k < w; k++ {
			l.byteAtU16[cu+k] = i // surrogate pair 中间：映射到 rune 起点，但标记为非法边界
		}
		l.byteAtU16[cu+w] = i + size
		l.validBoundary[cu+w] = true
		cu += w
		i += size
	}
	return l
}

// byteOffset 把 UTF-16 code unit 边界转换为 UTF-8 字节偏移。
// 越界或落在 surrogate pair 中间返回错误。
func (l *utf16Layout) byteOffset(u uint32) (int, error) {
	if uint64(u) > uint64(l.utf16Len) {
		return 0, fmt.Errorf("utf16 offset %d out of range [0,%d]", u, l.utf16Len)
	}
	if l.asciiOnly {
		return int(u), nil // ASCII: byteAtU16[u] = u, 全部边界合法
	}
	if !l.validBoundary[u] {
		return 0, fmt.Errorf("utf16 offset %d splits a surrogate pair", u)
	}
	return l.byteAtU16[u], nil
}

// ApplyTextEdits 把一组 TextEdit 应用到 src，返回新源码。
// 规则：偏移相对原文档；编辑区间不得重叠；按起点降序应用以避免偏移漂移。
func ApplyTextEdits(src string, edits []TextEdit) (string, error) {
	l := buildLayout(src)

	// 校验 + 转换为字节区间
	type byteEdit struct { start, end int; repl string }
	bes := make([]byteEdit, 0, len(edits))
	for _, e := range edits {
		if e.EndUtf16 < e.StartUtf16 {
			return "", fmt.Errorf("invalid edit: end %d < start %d", e.EndUtf16, e.StartUtf16)
		}
		bs, err := l.byteOffset(e.StartUtf16)
		if err != nil { return "", err }
		be, err := l.byteOffset(e.EndUtf16)
		if err != nil { return "", err }
		bes = append(bes, byteEdit{bs, be, e.Replacement})
	}
	// 按起点升序检查重叠
	sort.SliceStable(bes, func(i, j int) bool { return bes[i].start < bes[j].start })
	for i := 1; i < len(bes); i++ {
		if bes[i].start < bes[i-1].end {
			return "", fmt.Errorf("overlapping edits: [%d,%d) and [%d,%d)",
				bes[i-1].start, bes[i-1].end, bes[i].start, bes[i].end)
		}
	}
	// 单次分配、按段拷贝：新长度 = 原长 - Σ(被替换) + Σ(替换文本)。
	// 旧实现从后往前 `out = src[:s] + repl + src[e:]` 每次重建整串，
	// k 处编辑复制 O(k×N) 字节（1000 处/74KB → 74MB 分配）；这里 O(N + 总替换长)。
	extra := 0
	for _, e := range bes {
		extra += len(e.repl) - (e.end - e.start)
	}
	newLen := len(src) + extra
	if newLen < 0 {
		return "", fmt.Errorf("invalid edit: negative result length")
	}
	var b strings.Builder
	b.Grow(newLen)
	prev := 0
	for _, e := range bes {
		b.WriteString(src[prev:e.start])
		b.WriteString(e.repl)
		prev = e.end
	}
	b.WriteString(src[prev:])
	return b.String(), nil
}

// Utf16Length 返回源码的 UTF-16 code unit 长度（与 utf16.Encode 一致）。
func Utf16Length(src string) int {
	return len(utf16.Encode([]rune(src)))
}

// ByteToUtf16 把 UTF-8 字节偏移转换为 UTF-16 code unit 偏移（供 RENAME 生成 TextEdit）。
// 仅接受 rune 边界的字节偏移；落在多字节字符中间返回错误。
func ByteToUtf16(src string, byteOffset int) (uint32, error) {
	if byteOffset < 0 || byteOffset > len(src) {
		return 0, fmt.Errorf("byte offset %d out of range [0,%d]", byteOffset, len(src))
	}
	l := buildLayout(src)
	// 反查：byteAtU16[u] == byteOffset 且 u 是合法边界
	if l.asciiOnly {
		if byteOffset <= l.utf16Len {
			return uint32(byteOffset), nil
		}
		return 0, fmt.Errorf("byte offset %d is not a rune boundary", byteOffset)
	}
	for u := 0; u <= l.utf16Len; u++ {
		if l.byteAtU16[u] == byteOffset && l.validBoundary[u] {
			return uint32(u), nil
		}
	}
	return 0, fmt.Errorf("byte offset %d is not a rune boundary", byteOffset)
}
