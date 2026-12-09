package dev.remotepsi.semantic;

import dev.remotepsi.psi.SemanticRpcClient;

import java.util.concurrent.TimeUnit;

/**
 * HOVER 能力端到端验收（跨进程）：Java 客户端 -> Go tsgoserver -> tsc LSP。
 *
 * 验证生产 service.go/cmd/tsgoserver 的 HOVER op：
 *   1. quickInfo 文本含符号名与类型信息（真实 LSP，非静态壳）；
 *   2. hover 结果进入本地缓存后零 RPC（读缓存即时返回）；
 *   3. 换代后旧缓存被丢弃（返回 null）。
 *
 * 不改既有 TsgoRpcTest，独立编译运行。
 */
public final class TsgoHoverTest {
    private static final String SOURCE =
            "function add(a: number, b: number): number { return a + b; }\n" +
            "const sum = add(1, 2);\n";

    private static int pass = 0, fail = 0;

    private static void check(boolean cond, String msg) {
        if (cond) { pass++; System.out.println("  [PASS] " + msg); }
        else { fail++; System.out.println("  [FAIL] " + msg); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("usage: TsgoHoverTest <tsgoserver> <tsc> <outDir> <rootUri>");
            System.exit(2);
        }
        String server = args[0], tsc = args[1], outDir = args[2], rootUri = args[3];
        String uri = rootUri + "/hover-sample.ts";
        long documentId = 4101, snapshotId = 7101, version = 1;

        System.out.println("=== tsgo HOVER 端到端验收 ===");
        try (TcpRpcChannel channel = new TcpRpcChannel(server,
                "-tsc", tsc, "-out", outDir, "-root", rootUri)) {
            try (TcpSemanticRpcClient client = new TcpSemanticRpcClient(channel, documentId)) {
                client.openTsgo(uri, SOURCE, snapshotId, version);

                // offset 9 = 'add' 声明标识符起点。
                int off = 9;
                client.prefetchHover(uri, off).get(15, TimeUnit.SECONDS);

                long t = System.nanoTime();
                SemanticRpcClient.Hover h = client.hover(snapshotId, version, off, uri);
                double cacheMs = (System.nanoTime() - t) / 1_000_000.0;

                check(h != null, "hover 缓存命中（offset 9）");
                if (h != null) {
                    System.out.println("    contents = " + h.contents.replace('\n', ' '));
                    check(h.contents.contains("add"), "quickInfo 含符号名 add");
                    check(h.contents.contains("number"), "quickInfo 含类型信息 number");
                    check(h.startUtf16 > 0 || h.endUtf16 > 0, "hover 区间已映射为 UTF-16");
                }
                System.out.printf("  [timing] hover cache read = %.4f ms%n", cacheMs);
                check(cacheMs < 1.0, "读缓存零 IPC（< 1ms）");

                // 换代：旧缓存必须丢弃。
                client.switchSnapshot(snapshotId + 1, version + 1);
                SemanticRpcClient.Hover stale = client.hover(snapshotId + 1, version + 1, off, uri);
                check(stale == null, "换代后旧 hover 缓存被丢弃");
            }
        }

        System.out.printf("结果: %d passed, %d failed%n", pass, fail);
        if (fail != 0) System.exit(1);
    }
}
