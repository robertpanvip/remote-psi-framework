package dev.remotepsi.semantic;

import dev.remotepsi.psi.SemanticRpcClient;
import dev.remotepsi.psi.TsgoSemanticService;

/**
 * tsgo 生产装配验证（无 IDEA 启动）：验证系统属性开关控制 enabled/rpc 注入。
 *
 * 1. 未配置属性：enabled=false、rpc()=null（保持 NOOP 零副作用）；
 * 2. 配置 tsc/out/server：enabled=true、rpc(documentId) 返回真实 TcpSemanticRpcClient。
 *
 * hover 的真实 quickInfo + 缓存 + 换代由 TsgoHoverTest（端到端）覆盖，
 * IDE DocumentationProvider 消费由代码契约保证（只读 ctx.rpc.hover + 降级）。
 */
public final class TsgoAssemblyTest {
    private static int pass = 0, fail = 0;
    private static void check(boolean c, String m) {
        if (c) { pass++; System.out.println("  [PASS] " + m); }
        else { fail++; System.out.println("  [FAIL] " + m); }
    }

    public static void main(String[] args) {
        // 清掉可能残留的属性，验证零副作用路径。
        System.clearProperty(TsgoSemanticService.TSC_PROP);
        System.clearProperty(TsgoSemanticService.OUT_PROP);
        System.clearProperty(TsgoSemanticService.SERVER_PROP);
        TsgoSemanticService off = new TsgoSemanticService();
        check(!off.getEnabled(), "未配置时 enabled=false");
        check(off.rpc(4101L) == null, "未配置时 rpc()=null（NOOP 路径）");

        if (args.length < 3) {
            System.err.println("usage: TsgoAssemblyTest <tsgoserver> <tsc> <outDir>");
            System.exit(2);
        }
        System.setProperty(TsgoSemanticService.SERVER_PROP, args[0]);
        System.setProperty(TsgoSemanticService.TSC_PROP, args[1]);
        System.setProperty(TsgoSemanticService.OUT_PROP, args[2]);
        TsgoSemanticService on = new TsgoSemanticService();
        check(on.getEnabled(), "配置可执行文件后 enabled=true");
        SemanticRpcClient rpc = on.rpc(4101L);
        check(rpc != null, "rpc(documentId) 返回真实客户端");
        check(rpc instanceof TcpSemanticRpcClient, "真实客户端类型为 TcpSemanticRpcClient");
        on.close();

        System.out.printf("结果: %d passed, %d failed%n", pass, fail);
        if (fail != 0) System.exit(1);
    }
}
