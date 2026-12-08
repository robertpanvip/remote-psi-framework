package dev.remotepsi.psi

import com.intellij.lang.Language
import java.util.concurrent.ConcurrentHashMap

/**
 * 远程语言的语言标识。
 *
 * 每个远程语言引擎对应一个 RemoteLanguage 实例。它不是 LSP 概念，
 * 而是让 IntelliJ 平台把远程 PSI 识别为独立语言的句柄。
 *
 * 重要（Phase 4 实测）：Language 构造器会把语言 ID 注册到平台全局注册表，
 * 重复 new 相同 ID 会抛 ImplementationConflictException。必须用 getInstance 获取单例。
 */
class RemoteLanguage @Deprecated(
    "用 getInstance(String, String) 避免重复注册冲突",
    ReplaceWith("RemoteLanguage.getInstance(id, engineId)")
) constructor(id: String, engineId: String) : Language(id) {
    val engineId: String = engineId

    override fun getDisplayName(): String = "Remote PSI: $id"

    companion object {
        private val REGISTRY = ConcurrentHashMap<String, RemoteLanguage>()

        /** 获取（或首次创建）指定 ID 的语言单例。 */
        @JvmStatic
        fun getInstance(id: String, engineId: String): RemoteLanguage =
            REGISTRY.computeIfAbsent(id) { k -> RemoteLanguage(k, engineId) }
    }
}
