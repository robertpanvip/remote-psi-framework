//go:build tsgo_inproc
// +build tsgo_inproc

package inproc

import (
	"context"
	"strconv"
	"strings"

	"github.com/microsoft/typescript-go/internal/lsp/lsproto"
)

// semanticCapabilitiesCtx 返回声明了全部 semantic tokenTypes/modifiers 的 context。
// fork 的 encodeSemanticTokens 会按 client capabilities 过滤 server token：
// 若 TokenTypes 为空，所有 token 都被丢弃、编码结果为空数组。IDEA 侧语义高亮
// 需要真实 token，因此这里必须声明 client 支持 fork 的全部 legend（见 LS 的
// tokenTypes/tokenModifiers 定义），让 encodeSemanticTokens 保留所有 token。
func semanticCapabilitiesCtx(base context.Context) context.Context {
	types := []string{
		"namespace", "class", "enum", "interface", "struct", "typeParameter",
		"type", "parameter", "variable", "property", "enumMember", "decorator",
		"event", "function", "method", "macro", "label", "comment", "string",
		"keyword", "number", "regexp", "operator",
	}
	modifiers := []string{
		"declaration", "definition", "readonly", "static", "deprecated",
		"abstract", "async", "modification", "documentation", "defaultLibrary", "local",
	}
	caps := &lsproto.ResolvedClientCapabilities{}
	caps.TextDocument.SemanticTokens.TokenTypes = types
	caps.TextDocument.SemanticTokens.TokenModifiers = modifiers
	return lsproto.WithClientCapabilities(base, caps)
}

// semanticRoleForTokenType 把 fork 的 tokenType legend 索引映射为本框架的语义角色。
// legend 顺序见 semanticCapabilitiesCtx（与 fork internal/ls tokenTypes 一致）：
//
//	0=namespace 1=class 2=enum 3=interface 4=struct 5=typeParameter 6=type
//	7=parameter 8=variable 9=property 10=enumMember 11=decorator 12=event
//	13=function 14=method 15=macro ...
//
// 映射目标（Java RemoteSemanticHighlightAnnotator.keyOf）：1=function 2=parameter 3=variable。
func semanticRoleForTokenType(idx int) int {
	switch idx {
	case 7:
		return 2 // parameter
	case 8, 9, 10:
		return 3 // variable / property / enumMember
	case 13, 14:
		return 1 // function / method
	default:
		return 0 // 其余角色本框架暂不着色
	}
}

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

// hoverText 从 hover.contents 的联合类型里提取纯文本内容。
// TS quickInfo 通常返回 MarkupContent（markdown），其次是纯 string。
func hoverText(c lsproto.MarkupContentOrStringOrMarkedStringWithLanguageOrMarkedStrings) string {
	if c.MarkupContent != nil {
		return c.MarkupContent.Value
	}
	if c.String != nil {
		return *c.String
	}
	if c.MarkedStringWithLanguage != nil {
		return c.MarkedStringWithLanguage.Value
	}
	if c.MarkedStrings != nil {
		for _, ms := range *c.MarkedStrings {
			if ms.String != nil && *ms.String != "" {
				return *ms.String
			}
			if ms.MarkedStringWithLanguage != nil && ms.MarkedStringWithLanguage.Value != "" {
				return ms.MarkedStringWithLanguage.Value
			}
		}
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

// inlayLabelText 从 InlayHint.label 的联合类型里取纯文本：
// 直接 string 优先；否则把 InlayHintLabelPart 的 Value 依次拼接。
func inlayLabelText(label lsproto.StringOrInlayHintLabelParts) string {
	if label.String != nil {
		return *label.String
	}
	if label.InlayHintLabelParts != nil {
		var b strings.Builder
		for _, part := range *label.InlayHintLabelParts {
			if part != nil {
				b.WriteString(part.Value)
			}
		}
		return b.String()
	}
	return ""
}
