package tsgo

// LspPosition 是 LSP 的行/字符位置。character 是 UTF-16 code unit 计数。
type LspPosition struct {
	Line      int `json:"line"`
	Character int `json:"character"`
}

// LspRange 是 LSP 的文本范围。
type LspRange struct {
	Start LspPosition `json:"start"`
	End   LspPosition `json:"end"`
}

// LspLocation 是 LSP 的文件位置。
type LspLocation struct {
	URI   string   `json:"uri"`
	Range LspRange `json:"range"`
}

func utf16RuneLen(r rune) int {
	if r > 0xFFFF {
		return 2
	}
	return 1
}

// lineInfo 把源码按 \n 分行，返回每行的 UTF-16 长度。
func lineInfo(src string) (u16Lens []int) {
	u16Lens = make([]int, 0)
	u16 := 0
	for i := 0; i <= len(src); {
		if i == len(src) {
			u16Lens = append(u16Lens, u16)
			break
		}
		r, size := runeAt(src, i)
		if r == '\n' {
			u16Lens = append(u16Lens, u16)
			u16 = 0
			i++
			continue
		}
		u16 += utf16RuneLen(r)
		i += size
	}
	if len(u16Lens) == 0 {
		u16Lens = append(u16Lens, 0)
	}
	return u16Lens
}

// LspPositionForOffset 把 UTF-16 offset 转为 LSP 位置。
func LspPositionForOffset(src string, offUtf16 int) LspPosition {
	lens := lineInfo(src)
	if offUtf16 < 0 {
		offUtf16 = 0
	}
	// LSP 的行长度不包含换行符本身；累计 offset 时必须额外 +1（每个换行占 1 个 code unit）。
	acc := 0
	line := 0
	for i, l := range lens {
		if offUtf16 <= acc+l+1 {
			line = i
			break
		}
		acc += l + 1
		line = i + 1
	}
	if line >= len(lens) {
		line = len(lens) - 1
		acc = 0
		for _, l := range lens[:len(lens)-1] {
			acc += l + 1
		}
	}
	character := offUtf16 - acc
	if character < 0 {
		character = 0
	}
	if character > lens[line] {
		character = lens[line]
	}
	return LspPosition{Line: line, Character: character}
}

// LspOffsetForPosition 把 LSP 位置转回 UTF-16 offset。
func LspOffsetForPosition(src string, p LspPosition) int {
	lens := lineInfo(src)
	if p.Line < 0 {
		p.Line = 0
	}
	if p.Line >= len(lens) {
		p.Line = len(lens) - 1
	}
	off := 0
	for i := 0; i < p.Line; i++ {
		off += lens[i] + 1 // +1 for newline
	}
	off += p.Character
	if off > len(src) {
		off = len(src)
	}
	return off
}

// LspRangeToOffsets 把 LSP 范围转成 UTF-16 起止偏移。
func LspRangeToOffsets(src string, r LspRange) (start, end int) {
	start = LspOffsetForPosition(src, r.Start)
	end = LspOffsetForPosition(src, r.End)
	if end < start {
		start, end = end, start
	}
	return start, end
}
