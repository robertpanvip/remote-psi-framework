package dev.remotepsi.lifecycle;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 与 Go lifecycleserver 控制通道通信的客户端（line-oriented JSON over stdin/stdout）。
 * 这是 Phase 7 本地 TCP 控制通道的雏形；当前先验证控制消息语义。
 */
public final class ControlChannel implements AutoCloseable {
    private final Process process;
    private final BufferedWriter out;
    private final BufferedReader in;
    private long lastClock;

    public ControlChannel(String serverBinary) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(serverBinary);
        pb.redirectErrorStream(false);
        this.process = pb.start();
        this.out = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
    }

    /** 发送一条命令并返回响应；响应 ok=false 抛异常。 */
    public synchronized Map<String, Object> call(String cmd) throws IOException {
        out.write(cmd);
        out.write('\n');
        out.flush();
        String line = in.readLine();
        if (line == null) throw new IOException("control channel closed unexpectedly");
        Map<String, Object> resp = Json.parseObject(line);
        Object clock = resp.get("clock");
        if (clock != null) lastClock = Json.asLong(clock);
        if (!Json.asBool(resp.get("ok"))) {
            throw new IllegalStateException("control error: " + resp.get("error") + " (cmd=" + cmd + ")");
        }
        return resp;
    }

    /** 发送一条命令，不做 ok 断言（用于预期失败的场景，如乱序发布）。 */
    public synchronized Map<String, Object> callRaw(String cmd) throws IOException {
        out.write(cmd);
        out.write('\n');
        out.flush();
        String line = in.readLine();
        if (line == null) throw new IOException("control channel closed unexpectedly");
        Map<String, Object> resp = Json.parseObject(line);
        Object clock = resp.get("clock");
        if (clock != null) lastClock = Json.asLong(clock);
        return resp;
    }

    public long lastClock() { return lastClock; }

    public boolean isAlive() { return process.isAlive(); }

    @Override
    public void close() throws IOException {
        try {
            callRaw(Json.cmd("SHUTDOWN"));
        } catch (Exception ignored) {
        }
        out.close();
        in.close();
        process.destroy();
    }
}
