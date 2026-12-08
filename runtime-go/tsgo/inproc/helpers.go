//go:build tsgo_inproc
// +build tsgo_inproc

package inproc

import (
	"strconv"

	"github.com/microsoft/typescript-go/internal/lsp/lsproto"
)

// extractDiagnostics 从 DocumentDiagnosticResponse 联合类型里取出诊断条目。
func extractDiagnostics(resp lsproto.DocumentDiagnosticResponse) []*lsproto.Diagnostic {
	full := resp.FullDocumentDiagnosticReport
	if full == nil {
		return nil
	}
	return full.Items
}

// diagMessage 从 StringOrMarkupContent 里取纯文本。
func diagMessage(m lsproto.StringOrMarkupContent) string {
	if m.String != nil {
		return *m.String
	}
	if m.MarkupContent != nil {
		return m.MarkupContent.Value
	}
	return ""
}

// codeOf 从 IntegerOrString 取错误码字符串。
func codeOf(c *lsproto.IntegerOrString) string {
	if c == nil {
		return ""
	}
	if c.String != nil {
		return *c.String
	}
	if c.Integer != nil {
		return strconv.FormatInt(int64(*c.Integer), 10)
	}
	return ""
}

// extractLocations 从 Definition 联合类型里取所有 Location（兼容单个/数组/Link）。
func extractLocations(resp lsproto.DefinitionResponse) []lsproto.Location {
	out := make([]lsproto.Location, 0)
	if resp.Location != nil {
		out = append(out, *resp.Location)
	}
	if resp.Locations != nil {
		out = append(out, *resp.Locations...)
	}
	if resp.DefinitionLinks != nil {
		for _, link := range *resp.DefinitionLinks {
			if link != nil {
				out = append(out, lsproto.Location{Uri: link.TargetUri, Range: link.TargetSelectionRange})
			}
		}
	}
	return out
}
