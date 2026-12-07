package dev.remotepsi.runtime;

import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime SPI 加载器（整改 P1-5）。
 *
 * <p>两种注册方式：
 * <ol>
 *   <li>显式注册（测试/编程场景）：{@link #register(String, RuntimeFactory)}。</li>
 *   <li>ServiceLoader 自动发现：META-INF/services/dev.remotepsi.runtime.RemoteRuntimeProvider。</li>
 * </ol>
 *
 * <p>IntelliJ Adapter 只通过 {@link #create} 获取 Runtime，
 * 不知道任何具体实现（Go/Mock/Rust...）。
 */
public final class RemoteRuntimeLoader {
    private RemoteRuntimeLoader() {}

    /** Runtime 工厂：按配置创建实例。 */
    public interface RuntimeFactory {
        /** 实现标识（如 "go-documentserver" / "mock" / "rust"）。 */
        String id();
        /** 创建 Runtime 实例。 */
        RemoteRuntime create(Map<String, String> config);
    }

    private static final Map<String, RuntimeFactory> FACTORIES = new ConcurrentHashMap<>();

    static {
        // ServiceLoader 自动发现（java.util.ServiceLoader，META-INF/services）
        ServiceLoader.load(RuntimeFactory.class).forEach(f -> FACTORIES.put(f.id(), f));
    }

    /** 显式注册（覆盖同名 ServiceLoader 注册）。 */
    public static void register(String id, RuntimeFactory factory) {
        FACTORIES.put(id, factory);
    }

    /** 按 id 创建 Runtime。 */
    public static RemoteRuntime create(String id, Map<String, String> config) {
        RuntimeFactory f = FACTORIES.get(id);
        if (f == null) {
            throw new IllegalArgumentException("unknown runtime: " + id
                    + " (available: " + FACTORIES.keySet() + ")");
        }
        return f.create(config);
    }

    /** 当前已注册的实现 id（测试/诊断）。 */
    public static java.util.Set<String> availableIds() { return FACTORIES.keySet(); }

    /** Mock 工厂（静态注册入口，测试用）。 */
    public static void registerMock() {
        register("mock", new RuntimeFactory() {
            @Override public String id() { return "mock"; }
            @Override public RemoteRuntime create(Map<String, String> config) {
                return new MockRemoteRuntime();
            }
        });
    }

    /** Go documentserver 工厂（静态注册入口；配置键 "serverBinary"）。 */
    public static void registerGo() {
        register("go-documentserver", new RuntimeFactory() {
            @Override public String id() { return "go-documentserver"; }
            @Override public RemoteRuntime create(Map<String, String> config) {
                String bin = config.getOrDefault("serverBinary", "documentserver");
                return new GoRemoteRuntime(bin);
            }
        });
    }

    /** SharedMemory arena 工厂（配置键 "arenaPath"；读取外部 shmserver 发布的代）。 */
    public static void registerShm() {
        register("shm-arena", new RuntimeFactory() {
            @Override public String id() { return "shm-arena"; }
            @Override public RemoteRuntime create(Map<String, String> config) {
                String arena = config.get("arenaPath");
                if (arena == null) throw new IllegalArgumentException("shm-arena requires config arenaPath");
                // 反射创建：旧脚本只编译 runtime SPI 五文件时无需 shm 类在编译期存在；
                // 真正调用 registerShm/create 的装配方必须把 shm 包加入 classpath。
                try {
                    Class<?> cls = Class.forName("dev.remotepsi.shm.ShmRemoteRuntime");
                    return (RemoteRuntime) cls.getConstructor(java.nio.file.Path.class)
                            .newInstance(java.nio.file.Path.of(arena));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("shm-arena runtime unavailable (missing shm classes)", e);
                }
            }
        });
    }
}
