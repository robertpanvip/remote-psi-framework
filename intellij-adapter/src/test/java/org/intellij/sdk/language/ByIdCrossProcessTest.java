// 跨进程 byId 验收（docs/17 §9-4）：IDEA 进程内用真实树启动 ByIdCommandServer，
// Go 探针从 Snapshot 读真实 nodeId 发纯整数命令，验证返回结构与 Snapshot 一致。
//
// 流程：
//   1. 建真实 Snapshot → Factory → 原生 PSI 树，bind 到 ByidTreeService；
//   2. 启动 Go byidrealprobe 进程（创建 arena，打印 ARENA_READY，等 ready 信号）；
//   3. 读 ARENA_READY → ByIdServerService.start(doc, arena)（真实树 executor + start()）；
//   4. 写 ready 信号 → Go 探针发命令 → 读 RESULT 断言 N/N。
package org.intellij.sdk.language;

import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.*;
import dev.remotepsi.reader.SnapshotReader;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

public class ByIdCrossProcessTest extends BasePlatformTestCase {
    private static final long DOC = 9003L;

    public void testCrossProcessRealTreeServer() throws Exception {
        String snapPath = System.getProperty("rpsi.test.snapshot");
        assertNotNull("need -Drpsi.test.snapshot", snapPath);
        String probeBin = System.getProperty("rpsi.byid.probe");
        assertNotNull("need -Drpsi.byid.probe (path to byidrealprobe)", probeBin);

        SnapshotReader reader = SnapshotReader.open(Paths.get(snapPath));
        LightVirtualFile vf = new LightVirtualFile("doc-" + DOC + ".rpsi", RemoteFileType.INSTANCE, "");
        RemotePsiBridge bridge = RemotePsiBridge.get(getProject());
        String arena = "/dev/shm/rpsi-byid-real-" + DOC;
        Path ready = Paths.get("/tmp/rpsi-byid-ready-" + DOC);
        Files.deleteIfExists(ready);
        Process proc = null;
        try {
            bridge.bind(vf, reader, SemanticRpcClient.NOOP);
            new RemoteFileViewProviderFactory().createFileViewProvider(
                    vf, RemoteLanguage.getInstance("RemotePSI", "remote-engine"),
                    PsiManager.getInstance(getProject()), false);

            // 启动 Go 探针（建 arena + 等 ready 信号）。
            ProcessBuilder pb = new ProcessBuilder(probeBin,
                    "-arena", arena, "-snapshot", snapPath, "-ready", ready.toString());
            pb.redirectErrorStream(true);
            proc = pb.start();
            StringBuilder goOut = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));

            // 等 ARENA_READY。
            String line;
            long deadline = System.currentTimeMillis() + 8000;
            boolean arenaReady = false;
            while (System.currentTimeMillis() < deadline && (line = br.readLine()) != null) {
                goOut.append(line).append('\n');
                if (line.startsWith("ARENA_READY")) { arenaReady = true; break; }
            }
            assertTrue("Go probe created arena: " + goOut, arenaReady);

            // 在 IDEA 进程内打开 arena、用真实树 executor 启动 byId server。
            boolean started = ByIdServerService.getInstance().start(DOC, arena);
            assertTrue("ByIdServerService started with real tree", started);
            assertTrue("server running", ByIdServerService.getInstance().isRunning(DOC));

            // 放行 Go 探针发命令。
            Files.write(ready, "go\n".getBytes(StandardCharsets.UTF_8));

            // 读完剩余输出，找 RESULT。
            while ((line = br.readLine()) != null) goOut.append(line).append('\n');
            int exit = proc.waitFor();
            String result = "";
            for (String l : goOut.toString().split("\\n")) if (l.startsWith("RESULT")) result = l;
            System.out.println("[CROSS] Go probe output:\n" + goOut);
            assertEquals("Go probe exit 0", 0, exit);
            assertEquals("Go probe RESULT 6/6", "RESULT 6/6", result.trim());

            System.out.println("[CROSS] OK cross-process real-tree byId server answers Snapshot nodeId commands");
        } finally {
            if (proc != null) proc.destroyForcibly();
            ByIdServerService.getInstance().stop(DOC);
            Files.deleteIfExists(ready);
            bridge.unbind(vf);
            ByidTreeService.getInstance().unbind(DOC);
            reader.close();
        }
    }
}
