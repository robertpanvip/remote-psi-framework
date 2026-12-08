// 跨进程验证：Java byId 服务端连到 Go 创建的 arena，用假注册表响应 Go 的 getXxxById 命令。
// 与 runtime-go/cmd/byidprobe/main.go 配套。假表：resolve(4)=6, parent(4)=6, children(0)=[1,6,11]。
package dev.remotepsi.psi;

import java.nio.file.Paths;

public final class ByIdServerProbe {
    public static void main(String[] args) throws Exception {
        String arena = args.length > 0 ? args[0] : "/dev/shm/rpsi-byid-probe";
        long runMs = args.length > 1 ? Long.parseLong(args[1]) : 8000L;

        ByIdCommandServer.ByIdExecutor fake = new ByIdCommandServer.ByIdExecutor() {
            public long getParentById(long id) { return id == 4 ? 6 : (id == 6 ? 0 : -1L); }
            public long[] getChildrenById(long id) {
                if (id == 0) return new long[]{1, 6, 11};
                if (id == 6) return new long[]{7, 8, 9};
                return new long[0];
            }
            public long getFirstChildById(long id) { long[] c = getChildrenById(id); return c.length == 0 ? -1L : c[0]; }
            public long getLastChildById(long id) { long[] c = getChildrenById(id); return c.length == 0 ? -1L : c[c.length - 1]; }
            public long getNextSiblingById(long id) { return -1L; }
            public long getPrevSiblingById(long id) { return -1L; }
            public long getContainingFileById(long id) { return 0L; }
            public long resolveById(long id) { return id == 4 ? 6 : (id == 9 ? 11 : -1L); }
            public long[] getReferencesById(long id) { return id == 6 ? new long[]{4} : new long[0]; }
        };

        // 等 Go 端创建 arena（最多 5s）
        ByIdCommandServer server = null;
        long deadline = System.currentTimeMillis() + 5000;
        while (server == null && System.currentTimeMillis() < deadline) {
            try {
                server = ByIdCommandServer.open(Paths.get(arena), fake);
            } catch (Exception e) {
                Thread.sleep(50);
            }
        }
        if (server == null) throw new IllegalStateException("arena not ready: " + arena);
        try (ByIdCommandServer s = server) {
            System.out.println("JAVA_BYID_SERVER_READY " + arena);
            s.start();
            Thread.sleep(runMs);
            System.out.println("JAVA_BYID_SERVER_DONE");
        }
    }
}
