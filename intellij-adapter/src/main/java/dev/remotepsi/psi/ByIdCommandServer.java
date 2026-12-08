// byId 命令服务端（Java / IDEA 侧）：读反向 SPSC 环的纯整数请求，
// 查 PsiHandleRegistry 执行 getXxxById，把结果 id[] 写回响应环。
//
// 用户锁定架构（docs/17）：Java 建原生 PSI 树（PsiBuilder 消费 Go 事件），
// Go 通过 getXxxById 操作同一棵树。本类是这座桥的 Java 端：
//
//   Go --[byIdReq 环: op+uint64]--> ByIdCommandServer --PsiByIdService--> Java 原生 PSI 树
//   Go <--[byIdResp 环: status+uint64[]]-- ByIdCommandServer <--------------|
//
// 全程只有 uint64 id 过环；文本/坐标由 Go 本地 Snapshot 读取。
// PSI 执行通过 ByIdExecutor 接口注入，便于在 IDEA 读锁内安全调用、也便于单测注入假实现。
package dev.remotepsi.psi;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ByIdCommandServer implements AutoCloseable {
    /** 操作码，与 Go semantic.ByIdOp 一一对应。 */
    public interface Op {
        int GET_PARENT_BY_ID = 1;
        int GET_CHILDREN_BY_ID = 2;
        int GET_FIRST_CHILD_BY_ID = 3;
        int GET_LAST_CHILD_BY_ID = 4;
        int GET_NEXT_SIBLING_BY_ID = 5;
        int GET_PREV_SIBLING_BY_ID = 6;
        int GET_CONTAINING_FILE_BY_ID = 7;
        int FIND_CHILDREN_OF_TYPE_BY_ID = 8;
        int RESOLVE_BY_ID = 9;
        int GET_REFERENCES_BY_ID = 10;
        int IS_REFERENCE_TO_BY_ID = 11;
    }

    public static final long NULL_ID = 0xFFFF_FFFF_FFFF_FFFFL;

    /** PSI 执行器：入参/返回全是 long id；由调用方在 IDEA 读锁内实现。 */
    public interface ByIdExecutor {
        long getParentById(long id);
        long[] getChildrenById(long id);
        long getFirstChildById(long id);
        long getLastChildById(long id);
        long getNextSiblingById(long id);
        long getPrevSiblingById(long id);
        long getContainingFileById(long id);
        long resolveById(long id);
        long[] getReferencesById(long id);
    }

    // GlobalHeader 反向环偏移（与 Go arena.go 对齐）
    private static final int OFF_BYID_REQ_OFFSET = 112;
    private static final int OFF_BYID_REQ_CAPACITY = 120;
    private static final int OFF_BYID_RESP_OFFSET = 128;
    private static final int OFF_BYID_RESP_CAPACITY = 136;
    private static final int FRAME_HEADER = 16;
    private static final long MAGIC = 0x3153_5249_5350_5249L;

    private static final VarHandle LONG_VIEW = MethodHandles.byteBufferViewVarHandle(
            long[].class, ByteOrder.LITTLE_ENDIAN);

    private final FileChannel channel;
    private final Ring request;  // Go 写 / Java 读
    private final Ring response; // Java 写 / Go 读
    private final ByIdExecutor executor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    private ByIdCommandServer(FileChannel channel, Ring request, Ring response, ByIdExecutor executor) {
        this.channel = channel;
        this.request = request;
        this.response = response;
        this.executor = executor;
    }

    /** 打开 arena 的反向 byId 环。未启用（偏移为 0）时抛 IOException。 */
    public static ByIdCommandServer open(Path arenaPath, ByIdExecutor executor) throws IOException {
        FileChannel ch = FileChannel.open(arenaPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            ByteBuffer g = ch.map(FileChannel.MapMode.READ_ONLY, 0, 256).order(ByteOrder.LITTLE_ENDIAN);
            if ((long) LONG_VIEW.get(g, 0) != MAGIC) throw new IOException("bad arena magic");
            long reqOff = (long) LONG_VIEW.get(g, OFF_BYID_REQ_OFFSET);
            long reqCap = (long) LONG_VIEW.get(g, OFF_BYID_REQ_CAPACITY);
            long respOff = (long) LONG_VIEW.get(g, OFF_BYID_RESP_OFFSET);
            long respCap = (long) LONG_VIEW.get(g, OFF_BYID_RESP_CAPACITY);
            if (reqOff <= 0 || respOff <= 0 || reqCap < FRAME_HEADER + 8 || respCap != reqCap) {
                throw new IOException("byId rings not enabled in arena " + arenaPath
                        + " (reqOff=" + reqOff + " respOff=" + respOff + ")");
            }
            return new ByIdCommandServer(ch, mapRing(ch, reqOff, reqCap), mapRing(ch, respOff, respCap), executor);
        } catch (Throwable t) {
            ch.close();
            throw t;
        }
    }

    private static Ring mapRing(FileChannel ch, long off, long cap) throws IOException {
        ByteBuffer bb = ch.map(FileChannel.MapMode.READ_WRITE, off, FRAME_HEADER + cap)
                .order(ByteOrder.LITTLE_ENDIAN);
        return new Ring(bb, cap);
    }

    /** 处理一条环上请求：解码纯整数帧 → {@link #dispatch(byte[])} → 写回响应环。 */
    private void handleOne(long requestId, byte[] payload) {
        response.tryWrite(requestId, dispatch(payload));
    }

    /**
     * 纯整数帧分发：请求 payload → 响应 payload。环路径 handleOne 与进程内测试
     * 共用这一段逻辑，保证「真实 executor 测试」与「Go 跨进程命令」走完全相同的 op 分派。
     * 请求帧：[u32 op][u32 argc][u64 args...]；响应帧：[u32 status][u32 count][u64 ids...]。
     */
    public byte[] dispatch(byte[] payload) {
        if (payload.length < 8) return encode(1, new long[0]);
        ByteBuffer f = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int op = f.getInt(0);
        int argc = f.getInt(4);
        if (argc < 0 || payload.length < 8 + 8 * argc) return encode(1, new long[0]);
        long[] args = new long[argc];
        for (int i = 0; i < argc; i++) args[i] = f.getLong(8 + i * 8);

        long[] out;
        try {
            switch (op) {
                case Op.GET_PARENT_BY_ID: out = one(executor.getParentById(args[0])); break;
                case Op.GET_CHILDREN_BY_ID: out = executor.getChildrenById(args[0]); break;
                case Op.GET_FIRST_CHILD_BY_ID: out = one(executor.getFirstChildById(args[0])); break;
                case Op.GET_LAST_CHILD_BY_ID: out = one(executor.getLastChildById(args[0])); break;
                case Op.GET_NEXT_SIBLING_BY_ID: out = one(executor.getNextSiblingById(args[0])); break;
                case Op.GET_PREV_SIBLING_BY_ID: out = one(executor.getPrevSiblingById(args[0])); break;
                case Op.GET_CONTAINING_FILE_BY_ID: out = one(executor.getContainingFileById(args[0])); break;
                case Op.RESOLVE_BY_ID: out = one(executor.resolveById(args[0])); break;
                case Op.GET_REFERENCES_BY_ID: out = executor.getReferencesById(args[0]); break;
                case Op.IS_REFERENCE_TO_BY_ID:
                    out = one(executor.resolveById(args[0]) == args[1] ? 1L : 0L);
                    break;
                default:
                    return encode(1, new long[0]);
            }
            return encode(0, out == null ? new long[0] : out);
        } catch (Throwable t) {
            return encode(1, new long[0]);
        }
    }

    /** 仅进程内测试用：不打开 arena，直接构造一个只含 executor 的分发器。 */
    public static ByIdCommandServer forDispatch(ByIdExecutor executor) {
        return new ByIdCommandServer(null, null, null, executor);
    }

    /** 响应帧的 status：0=成功。 */
    public static int responseStatus(byte[] resp) {
        return ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
    }

    /** 解码响应帧：[u32 status][u32 count][u64 ids...]，供测试对拍。 */
    public static long[] decodeStatus(byte[] resp) {
        ByteBuffer b = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN);
        int status = b.getInt(0);
        int count = b.getInt(4);
        long[] ids = new long[count];
        for (int i = 0; i < count; i++) ids[i] = b.getLong(8 + i * 8);
        return ids;
    }

    /** 编码请求帧：[u32 op][u32 argc][u64 args...]，供测试构造。 */
    public static byte[] encodeRequest(int op, long... args) {
        ByteBuffer b = ByteBuffer.allocate(8 + 8 * args.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, op);
        b.putInt(4, args.length);
        for (int i = 0; i < args.length; i++) b.putLong(8 + i * 8, args[i]);
        return b.array();
    }

    private static long[] one(long id) { return new long[]{id}; }

    /** 响应帧：[u32 status][u32 count][u64 id]... */
    private static byte[] encode(int status, long[] ids) {
        ByteBuffer b = ByteBuffer.allocate(8 + 8 * ids.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, status);
        b.putInt(4, ids.length);
        for (int i = 0; i < ids.length; i++) b.putLong(8 + i * 8, ids[i]);
        return b.array();
    }

    /** 启动后台轮询线程。 */
    public void start() {
        if (!running.compareAndSet(false, true)) return;
        worker = new Thread(() -> {
            Scratch scratch = new Scratch();
            while (running.get()) {
                long requestId = request.tryReadInto(scratch);
                if (requestId != 0) {
                    handleOne(requestId, scratch.consume());
                    continue;
                }
                Thread.yield();
            }
        }, "byid-command-server");
        worker.setDaemon(true);
        worker.start();
    }

    /** 单步处理（测试/手动驱动用，不启线程）。返回是否读到一帧。 */
    public boolean pollOnce() {
        Scratch scratch = new Scratch();
        long requestId = request.tryReadInto(scratch);
        if (requestId == 0) return false;
        handleOne(requestId, scratch.consume());
        return true;
    }

    @Override public void close() throws IOException {
        running.set(false);
        if (worker != null) {
            try { worker.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        channel.close();
    }

    private static final class Scratch {
        byte[] buf = new byte[128];
        byte[] consume() { byte[] out = buf; buf = new byte[128]; return out; }
    }

    // ---- SPSC Ring 视图（与 Go commandring.go 布局一致）----
    private static final class Ring {
        final ByteBuffer bb;
        final long cap;
        Ring(ByteBuffer bb, long cap) { this.bb = bb; this.cap = cap; }

        long head() { return (long) LONG_VIEW.getAcquire(bb, 0); }
        void setHead(long v) { LONG_VIEW.setRelease(bb, 0, v); }
        long tail() { return (long) LONG_VIEW.getAcquire(bb, 8); }
        void setTail(long v) { LONG_VIEW.setRelease(bb, 8, v); }

        boolean tryWrite(long requestId, byte[] payload) {
            int total = FRAME_HEADER + payload.length;
            if (total > cap) return false;
            long h = head(), t = tail();
            if (total > cap - (h - t)) return false;
            byte[] frame = new byte[total];
            ByteBuffer f = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            f.putInt(0, payload.length); f.putInt(4, 0); f.putLong(8, requestId);
            System.arraycopy(payload, 0, frame, FRAME_HEADER, payload.length);
            writeBytes(h, frame);
            setHead(h + total);
            return true;
        }

        long tryReadInto(Scratch s) {
            long t = tail(), h = head();
            long avail = h - t;
            if (avail < FRAME_HEADER) return 0;
            byte[] header = readBytes(t, FRAME_HEADER);
            ByteBuffer f = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            int plen = f.getInt(0);
            long total = FRAME_HEADER + (long) plen;
            if (total > cap || avail < total) return 0;
            byte[] frame = readBytes(t, (int) total);
            long requestId = ByteBuffer.wrap(frame, 8, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
            s.buf = java.util.Arrays.copyOfRange(frame, FRAME_HEADER, frame.length);
            setTail(t + total);
            return requestId;
        }

        private void writeBytes(long pos, byte[] b) {
            int start = (int) (pos & (cap - 1));
            int first = Math.min(b.length, (int) cap - start);
            for (int i = 0; i < first; i++) bb.put(FRAME_HEADER + start + i, b[i]);
            for (int i = first; i < b.length; i++) bb.put(FRAME_HEADER + i - first, b[i]);
        }

        private byte[] readBytes(long pos, int len) {
            int start = (int) (pos & (cap - 1));
            int first = Math.min(len, (int) cap - start);
            byte[] out = new byte[len];
            for (int i = 0; i < first; i++) out[i] = bb.get(FRAME_HEADER + start + i);
            for (int i = first; i < len; i++) out[i] = bb.get(FRAME_HEADER + i - first);
            return out;
        }
    }
}
