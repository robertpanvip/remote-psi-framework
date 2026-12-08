// 研究分支批量验证：多条源码逐例用 Go 事件构建原生 AST，与 IDEA 官方
// lexer/parser 构建结果逐字节比对，证明路线的正确性是普遍的而非单例。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

public class PsiBuilderBatchTest extends BasePlatformTestCase {

    private com.intellij.openapi.application.AccessToken logToken;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = PsiBuilderNativeAstTest.installNoiseFilter();
    }

    @Override protected void tearDown() throws Exception {
        if (logToken != null) logToken.finish();
        super.tearDown();
    }

    public void testBatchFromGoEvents() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.batch", "/tmp/poc-batch-protocol.txt");
        String text = new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8);
        List<NativeBuildProtocol> cases = parseBatch(text);

        int ok = 0, fail = 0, mismatch = 0;
        StringBuilder firstDiff = new StringBuilder();
        for (NativeBuildProtocol protocol : cases) {
            EventDrivenPsiParser parser = new EventDrivenPsiParser(protocol.events);
            PsiBuilder builder = new PsiBuilderFactoryImpl().createBuilder(
                    new SimpleMinDefinition(), new RemoteTokenLexer(protocol.tokens), protocol.src);
            ASTNode built = parser.parse(SimpleMinDefinition.FILE, builder);
            ASTNode expected = SimpleParsingDumpTest.build(protocol.src);
            String got = SimpleParsingDumpTest.dump(built);
            String want = SimpleParsingDumpTest.dump(expected);
            mismatch += parser.getMismatchCount();
            if (got.equals(want)) {
                ok++;
            } else {
                fail++;
                if (fail <= 3) {
                    firstDiff.append("case src=").append(protocol.src).append('\n')
                            .append("  GOT : ").append(got).append('\n')
                            .append("  WANT: ").append(want).append('\n');
                }
            }
        }
        System.out.println("[PK-BATCH] cases=" + cases.size() + " ok=" + ok
                + " fail=" + fail + " tokenMismatches=" + mismatch);
        if (firstDiff.length() > 0) System.out.println("[PK-BATCH] first diffs:\n" + firstDiff);
        assertEquals("all Go-event-built trees must equal IDEA native trees", 0, fail);
        assertEquals("token streams must align", 0, mismatch);
    }

    private static List<NativeBuildProtocol> parseBatch(String text) {
        List<NativeBuildProtocol> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (line.startsWith("BEGIN")) {
                cur.setLength(0);
            } else if (line.startsWith("END")) {
                out.add(NativeBuildProtocol.parse(cur.toString()));
            } else if (!line.isEmpty()) {
                cur.append(line).append('\n');
            }
        }
        return out;
    }
}
