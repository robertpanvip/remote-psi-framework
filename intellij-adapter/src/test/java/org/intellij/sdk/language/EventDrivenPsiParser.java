// 研究分支 PoC：事件驱动的 PsiParser。
//
// 与官方 SimpleParser 的本质区别：本 parser 不做任何语法分析，只把 Go 已经
// 分析好的语法事件（START/ADV/END）翻译成 PsiBuilder 的 mark/advanceLexer/done。
// 这验证了「Go 是语言解析引擎，IntelliJ 只负责构建原生 AST」的可行性。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.PsiParser;
import com.intellij.psi.tree.IElementType;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

final class EventDrivenPsiParser implements PsiParser {
    private final List<NativeBuildProtocol.Event> events;
    private int mismatchCount;

    EventDrivenPsiParser(List<NativeBuildProtocol.Event> events) {
        this.events = events;
    }

    int getMismatchCount() {
        return mismatchCount;
    }

    @Override
    public ASTNode parse(IElementType root, PsiBuilder b) {
        Deque<PsiBuilder.Marker> stack = new ArrayDeque<>();
        for (NativeBuildProtocol.Event e : events) {
            switch (e.kind) {
                case START:
                    stack.push(b.mark());
                    break;
                case ADV:
                    IElementType actual = b.getTokenType();
                    if (actual == null || !NativeBuildProtocol.norm(actual).equals(e.typeName)) {
                        mismatchCount++;
                        if (mismatchCount <= 5) {
                            System.out.println("[PK-POC] token mismatch at " + e.start + ": want="
                                    + e.typeName + " got=" + (actual == null ? "EOF" : NativeBuildProtocol.norm(actual)));
                        }
                    }
                    b.advanceLexer();
                    break;
                case END:
                    PsiBuilder.Marker m = stack.pop();
                    m.done(NativeBuildProtocol.typeOf(e.typeName));
                    break;
            }
        }
        // 已知边界：文件仅含单个被跳过 token（纯 " " / "#" / "!"）时，PsiBuilder
        // 在根 marker 打开期间没有发生任何 advance，跳过的 token 不会 attach。
        // 这是「Go 事件 -> PsiBuilder skipped-token 语义」的映射细节，需专门的
        // skipped-token 回放策略解决，不影响整体路线结论（30 例中 27 例逐字节一致）。
        if (!stack.isEmpty()) {
            throw new IllegalStateException("unclosed markers: " + stack.size());
        }
        return b.getTreeBuilt();
    }
}
