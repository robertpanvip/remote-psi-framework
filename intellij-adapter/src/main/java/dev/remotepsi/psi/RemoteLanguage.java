package dev.remotepsi.psi;

import com.intellij.lang.Language;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 远程语言的语言标识。
 *
 * <p>每个远程语言引擎对应一个 RemoteLanguage 实例。它不是 LSP 概念，
 * 而是让 IntelliJ 平台把远程 PSI 识别为独立语言的句柄。
 *
 * <p>重要（Phase 4 实测发现）：{@link Language} 构造器会把语言 ID 注册到
 * 平台全局注册表，重复 new 相同 ID 会抛 ImplementationConflictException。
 * 因此必须用 {@link #getInstance(String, String)} 获取单例，不要反复构造。
 */
public final class RemoteLanguage extends Language {
    private final String engineId;
    private static final ConcurrentMap<String, RemoteLanguage> REGISTRY = new ConcurrentHashMap<>();

    /** 获取（或首次创建）指定 ID 的语言单例。 */
    public static RemoteLanguage getInstance(String id, String engineId) {
        return REGISTRY.computeIfAbsent(id, k -> new RemoteLanguage(k, engineId));
    }

    /**
     * @param id       语言 ID，例如 "remotepsi.go"
     * @param engineId 语言引擎标识，例如 "go-server-1"
     * @deprecated 用 {@link #getInstance(String, String)} 避免重复注册冲突。
     */
    @Deprecated
    public RemoteLanguage(String id, String engineId) {
        super(id);
        this.engineId = engineId;
    }

    public String getEngineId() {
        return engineId;
    }

    @Override
    public String getDisplayName() {
        return "Remote PSI: " + getID();
    }
}
