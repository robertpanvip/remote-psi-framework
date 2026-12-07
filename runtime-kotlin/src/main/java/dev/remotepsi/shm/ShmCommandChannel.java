package dev.remotepsi.shm;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SPSC 共享内存命令通道（Phase 10 第二阶段②，Linux）。
 *
 * <p>Java 写请求环（producer）、读结果环（consumer）；Go 侧 shmserver 反向。
 * payload 为 line-JSON，与 documentserver 既有命令协议完全一致（零新协议）。
 *
 * <p><b>超时语义（修复 R33）</b>：{@link #call(String, long)} 带 deadline，
 * 后端挂起/崩溃时抛 IOException，绝不永久阻塞调用线程——这是相对 TCP 通道
 * （TcpRpcChannel.readLine 无超时）的关键改进。
 *
 * <p>布局与 Go runtime-go/shm/commandring.go 一一对应：
 * ring = header(16B: head u64 + tail u64) + data[capacity]（2 的幂）。
 * 帧 = [u32 payloadLen][u32 flags][u64 requestId][payload]，可环绕两段读写。
 */
public final class ShmCommandChannel implements AutoCloseable {

    private static final int FRAME_HEADER = 16;
    private static final int OFF_CMD_OFFSET = 80;
    private static final int OFF_CMD_CAPACITY = 88;
    private static final int OFF_RESP_OFFSET = 96;
    private static final int OFF_RESP_CAPACITY = 104;
    private static final long MAGIC = 0x3153_5249_5350_5249L;

    private static final VarHandle LONG_VIEW = MethodHandles.byteBufferViewVarHandle(
            long[].class, ByteOrder.LITTLE_ENDIAN);

    private final FileChannel channel;
    private final Ring request;   //Java 写 / Go 读
    private final Ring response;  //Go 写 / Java 读
    private final AtomicLong nextRequestId = new AtomicLong(1);
    private final long defaultTimeoutMs;

    private ShmCommandChannel(FileChannel channel, Ring request, Ring response, long defaultTimeoutMs) {
        this.channel = channel;
        this.request = request;
        this.response = response;
        this.defaultTimeoutMs = defaultTimeoutMs;
    }

    /** 打开 arena 的命令环；未启用命令环时抛 IOException。 */
    public static ShmCommandChannel open(Path arenaPath, long defaultTimeoutMs) throws IOException {
        FileChannel ch = FileChannel.open(arenaPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            ByteBuffer g = ch.map(FileChannel.MapMode.READ_ONLY, 0, 256).order(ByteOrder.LITTLE_ENDIAN);
            if ((long) LONG_VIEW.get(g, 0) != MAGIC) throw new IOException("bad arena magic");
            long cmdOff = (long) LONG_VIEW.get(g, OFF_CMD_OFFSET);
            long cap = (long) LONG_VIEW.get(g, OFF_CMD_CAPACITY);
            long respOff = (long) LONG_VIEW.get(g, OFF_RESP_OFFSET);
            long respCap = (long) LONG_VIEW.get(g, OFF_RESP_CAPACITY);
            if (cmdOff <= 0 || cap < FRAME_HEADER + 64 || respOff <= 0 || respCap != cap) {
                throw new IOException("command rings not enabled in arena " + arenaPath
                        + " (cmdOff=" + cmdOff + " cap=" + cap + ")");
            }
            Ring req = mapRing(ch, cmdOff, cap);
            Ring resp = mapRing(ch, respOff, respCap);
            return new ShmCommandChannel(ch, req, resp, defaultTimeoutMs);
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

    /** 提交一条 line-JSON 命令并等待结果；超时抛 IOException（R33 修复）。 */
    public Map<String, Object> call(String cmd) throws IOException {
        return call(cmd, defaultTimeoutMs);
    }

    public Map<String, Object> call(String cmd, long timeoutMs) throws IOException {
        byte[] payload = cmd.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        long requestId = nextRequestId.incrementAndGet();
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;

        // 1. 写请求环（满则退避；超时抛异常）
        while (!request.tryWrite(requestId, payload)) {
            if (System.nanoTime() >= deadline) {
                throw new IOException("command request ring full after " + timeoutMs + "ms");
            }
            Thread.yield();
        }

        // 2. 轮询结果环，匹配 requestId（并发调用按 id 区分）
        while (true) {
            long id = response.tryReadInto(scratch);
            if (id != 0) {
                byte[] result = scratch.consume();
                if (id == requestId) {
                    return dev.remotepsi.lifecycle.Json.parseObject(
                            new String(result, java.nio.charset.StandardCharsets.UTF_8));
                }
                // 其他请求的结果：本通道为单线程 call 设计；并发场景由调用方串行化。
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("command timeout after " + timeoutMs + "ms (requestId=" + requestId + ")");
            }
            Thread.yield();
        }
    }

    private final Scratch scratch = new Scratch();

    /** 读出的 payload 暂存（避免每次分配）。 */
    private static final class Scratch {
        byte[] buf = new byte[1024];
        byte[] consume() { byte[] out = buf; buf = new byte[1024]; return out; }
    }

    /** 请求环是否为空（观测用）。 */
    public long pendingRequests() { return request.pending(); }
    /** 结果环待读数（观测用）。 */
    public long pendingResponses() { return response.pending(); }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    // ---- SPSC Ring 视图 ----
    private static final class Ring {
        final ByteBuffer bb;   // header(16B) + data[cap]
        final long cap;
        Ring(ByteBuffer bb, long cap) { this.bb = bb; this.cap = cap; }

        long head() { return (long) LONG_VIEW.getAcquire(bb, 0); }
        void setHead(long v) { LONG_VIEW.setRelease(bb, 0, v); }
        long tail() { return (long) LONG_VIEW.getAcquire(bb, 8); }
        void setTail(long v) { LONG_VIEW.setRelease(bb, 8, v); }
        long pending() { return head() - tail(); }

        boolean tryWrite(long requestId, byte[] payload) {
            int total = FRAME_HEADER + payload.length;
            if (total > cap) return false;
            long h = head();
            long t = tail(); // acquire：看到 consumer 归还的空间
            if (total > cap - (h - t)) return false;
            byte[] frame = new byte[total];
            ByteBuffer f = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
            f.putInt(0, payload.length);
            f.putInt(4, 0);
            f.putLong(8, requestId);
            System.arraycopy(payload, 0, frame, FRAME_HEADER, payload.length);
            writeBytes(h, frame);
            setHead(h + total); // release
            return true;
        }

        /** 读一帧到 scratch；返回 requestId，0=无完整帧。 */
        long tryReadInto(Scratch s) {
            long t = tail();
            long h = head(); // acquire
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
            setTail(t + total); // release
            return requestId;
        }

        private void writeBytes(long pos, byte[] b) {
            int start = (int) (pos & (cap - 1));
            int first = Math.min(b.length, (int) cap - start);
            for (int i = 0; i < first; i++) bb.put(FRAME_HEADER + start + i, b[i]);
            for (int i = first; i < b.length; i++) bb.put(FRAME_HEADER + (i - first), b[i]);
        }

        private byte[] readBytes(long pos, int len) {
            int start = (int) (pos & (cap - 1));
            int first = Math.min(len, (int) cap - start);
            byte[] out = new byte[len];
            for (int i = 0; i < first; i++) out[i] = bb.get(FRAME_HEADER + start + i);
            for (int i = first; i < len; i++) out[i] = bb.get(FRAME_HEADER + (i - first));
            return out;
        }
    }
}
