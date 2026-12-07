package dev.remotepsi.psi;
import static org.junit.Assert.*;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.EditorFactory;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.SemanticRpcClient.TextEdit;

/**
 * Phase 7 平台层验证：把语义 RPC 返回的 TextEdit 在真实 IntelliJ Document 上
 * 用 WriteCommand/WriteAction 应用（不是 mock），验证 Rename 回写路径可用。
 *
 * <p>关键：TextEdit 区间是 UTF-16 code unit，与 IntelliJ Document 偏移语义一致；
 * 中文/emoji 场景验证偏移不串位。
 */
public class DocumentWriteTest extends BasePlatformTestCase {
    private int checkCount = 0;

    private void pass(String label) {
        checkCount++;
        System.out.println("  PASS  " + label);
    }

    /** 在真实 Document 上按 UTF-16 区间应用 TextEdit（WriteAction 内）。 */
    private void applyEdits(Document doc, TextEdit[] edits) {
        // IntelliJ Document 修改必须在 WriteCommand 内（实测：仅 WriteAction 不够，
        // DocumentImpl.assertInsideCommand 要求 CommandProcessor 上下文）。
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            TextEdit[] sorted = edits.clone();
            java.util.Arrays.sort(sorted, (a, b) -> Integer.compare(b.startUtf16, a.startUtf16));
            for (TextEdit e : sorted) {
                doc.replaceString(e.startUtf16, e.endUtf16, e.replacement);
            }
        });
    }

    public void testWriteCommandAppliesTextEdits() {
        Document doc = EditorFactory.getInstance().createDocument("func add(a, b) { return a; }");
        assertNotNull(doc);
        assertEquals("func add(a, b) { return a; }", doc.getText());

        // 模拟 Go RENAME(param a -> x) 返回的 TextEdit:
        // 参数 a 在 "(a, b)" 即 offset 9，引用 a 在 "return a" 即 offset 24
        applyEdits(doc, new TextEdit[]{
                new TextEdit(9, 10, "x"),
                new TextEdit(24, 25, "x"),
        });
        assertEquals("func add(x, b) { return x; }", doc.getText());
        pass("WriteAction 应用 2 个 TextEdit（参数重命名）");

    }

    public void testWriteCommandAppliesChineseTextEdits() {
        Document doc = EditorFactory.getInstance().createDocument("func 加法(甲) { return 甲; }");
        // 中文每字 1 UTF-16 code unit；改名 加法->求和 [5,7)，参数 甲->乙 [8,9)，引用 [20,21)
        applyEdits(doc, new TextEdit[]{
                new TextEdit(5, 7, "求和"),
                new TextEdit(20, 21, "乙"),
                new TextEdit(8, 9, "乙"),
        });
        assertEquals("func 求和(乙) { return 乙; }", doc.getText());
        pass("WriteAction 应用中文 TextEdit（UTF-16 偏移正确）");

    }

    public void testTextEditRangeMatchesDocumentLength() {
        String src = "a😀b"; // emoji = 2 UTF-16 code units
        Document doc = EditorFactory.getInstance().createDocument(src);
        assertEquals(4, doc.getTextLength()); // a(1)+emoji(2)+b(1)
        applyEdits(doc, new TextEdit[]{new TextEdit(1, 3, "❤")});
        assertEquals("a❤b", doc.getText());
        assertEquals(3, doc.getTextLength());
        pass("emoji surrogate pair 的 UTF-16 区间在 Document 上正确");
    }
}
