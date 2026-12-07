package dev.remotepsi.semantic;

import dev.remotepsi.lifecycle.Json;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 本地 TCP 语义 RPC 通道（Phase 7）。
 *
 * <p>启动 semanticserver 子进程，读取其首行 "PORT &lt;n&gt;"，建立 TCP 连接，
 * 之后 line-JSON 请求/响应。所有 I/O 由 {@link #call} 的 synchronized 保护，
 * 单连接串行（异步由客户端线程池在调用方实现）。
 */
public final class TcpRpcChannel implements AutoCloseable {
    private final Process server;
    private final Socket socket;
    private final BufferedReader in;
    private final BufferedWriter out;
    private final int port;

    public TcpRpcChannel(String serverBinary) throws IOException {
        this(serverBinary, new String[0]);
    }

    /** 启动带参数的服务子进程（tsgo 桥接需要 -tsc/-out/-root）。 */
    public TcpRpcChannel(String serverBinary, String... args) throws IOException {
        String[] argv = new String[args.length + 1];
        argv[0] = serverBinary;
        System.arraycopy(args, 0, argv, 1, args.length);
        this.server = new ProcessBuilder(argv).redirectErrorStream(false).start();
        // 读首行 PORT（带超时轮询，避免子进程未就绪时阻塞永久）
        BufferedReader boot = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8));
        String line = boot.readLine();
        if (line == null || !line.startsWith("PORT ")) {
            throw new IOException("semanticserver did not report port: " + line);
        }
        this.port = Integer.parseInt(line.trim().substring(5).trim());
        this.socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
        this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
        this.out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
    }

    public int port() { return port; }

    public synchronized Map<String, Object> call(String cmd) throws IOException {
        out.write(cmd);
        out.write('\n');
        out.flush();
        String resp = in.readLine();
        if (resp == null) throw new IOException("TCP channel closed");
        return Json.parseObject(resp);
    }

    @Override
    public void close() throws IOException {
        try { call(Json.cmd("SHUTDOWN")); } catch (Exception ignored) {}
        try { socket.close(); } catch (Exception ignored) {}
        server.destroy();
    }
}
