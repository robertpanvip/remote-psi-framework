package dev.remotepsi.shm;

import dev.remotepsi.lifecycle.Json;

import java.nio.file.Path;
import java.util.Map;

/**
 * 命令环观察测试（key=value 输出供 verify_shm_cmd.py 比对）。
 * 用法: ShmCommandTest arena=/dev/shm/xxx timeoutMs=3000 scenario=ping|change|timeout
 */
public final class ShmCommandTest {
    public static void main(String[] args) throws Exception {
        String arena = null, scenario = "ping";
        long timeoutMs = 3000;
        for (String a : args) {
            if (a.startsWith("arena=")) arena = a.substring(6);
            else if (a.startsWith("scenario=")) scenario = a.substring(9);
            else if (a.startsWith("timeoutMs=")) timeoutMs = Long.parseLong(a.substring(10));
        }
        if (arena == null) throw new IllegalArgumentException("arena= required");

        try (ShmCommandChannel ch = ShmCommandChannel.open(Path.of(arena), timeoutMs)) {
            if (scenario.equals("ping")) {
                Map<String, Object> r = ch.call(Json.cmd("PING"));
                check("ping.ok", Json.asBool(r.get("ok")));
                check("ping.pong", "PONG".equals(String.valueOf(r.get("sourceText"))));
                System.out.println("SCENARIO_OK");
            } else if (scenario.equals("change")) {
                // 先查询权威文本，再发一条 UTF-16 编辑（在开头插入 "func added() {} "）
                Map<String, Object> q = ch.call(Json.cmd("QUERY_DOCUMENT"));
                check("query.ok", Json.asBool(q.get("ok")));
                String edit = "{\"op\":\"CHANGE_DOCUMENT\",\"documentId\":9300,\"version\":2,"
                        + "\"edits\":[{\"startUtf16\":0,\"endUtf16\":0,"
                        + "\"replacement\":\"" + "func added() {} " + "\"}]}";
                Map<String, Object> r = ch.call(edit, timeoutMs);
                check("change.ok", Json.asBool(r.get("ok")));
                check("change.version", Json.asLong(r.get("version")) == 2);
                String text = String.valueOf(r.get("sourceText"));
                check("change.text.prefix", text.startsWith("func added() {} "));
                System.out.println("RESULT snapshotId=" + Json.asLong(r.get("snapshotId")));
                System.out.println("RESULT activeSlot=" + Json.asLong(r.get("activeSlot")));
                System.out.println("RESULT sourceText=" + text);
                // 再查一次确认权威文本已更新
                Map<String, Object> q2 = ch.call(Json.cmd("QUERY_DOCUMENT"));
                check("query2.text", String.valueOf(q2.get("sourceText")).equals(text));
                System.out.println("SCENARIO_OK");
            } else if (scenario.equals("call-once")) {
                // 供 Python 精确控制时序（如 SIGSTOP server 后验证超时）。
                String op = null;
                for (String a : args) if (a.startsWith("op=")) op = a.substring(3);
                if (op == null) throw new IllegalArgumentException("call-once requires op=");
                try {
                    Map<String, Object> r = ch.call(op, timeoutMs);
                    System.out.println("RESULT ok=" + Json.asBool(r.get("ok"))
                            + " error=" + String.valueOf(r.get("error")));
                    System.out.println("SCENARIO_OK");
                } catch (java.io.IOException e) {
                    System.out.println("TIMEOUT " + e.getMessage());
                    System.out.println("SCENARIO_TIMEOUT");
                }
            } else if (scenario.equals("timeout")) {
                throw new IllegalArgumentException("timeout scenario driven by verify_shm_cmd.py");
            } else {
                throw new IllegalArgumentException("unknown scenario: " + scenario);
            }
        }
    }

    private static void check(String label, boolean cond) {
        System.out.println((cond ? "PASS " : "FAIL ") + label);
        if (!cond) throw new AssertionError("check failed: " + label);
    }
}
