// 通用元素类型工厂（生产版，零语言语义）。
//
// 与 test 版 SimpleTypes 的本质区别：不硬编码任何具体语言的节点类型。
// Go（或 Rust）语言服务在构建协议里输出 elementType 的名字字符串，本工厂按名字
// 惰性创建并缓存 IElementType 实例——Kotlin 侧只认名字，不解释语言语义。
// 换语言/换后端只改发射端输出的名字，本文件零改动。
package dev.remotepsi.nativeast

import com.intellij.lang.Language
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import java.util.concurrent.ConcurrentHashMap

/** 唯一的远程语言句柄。语言语义在 Go/Rust 侧，这里只是一个 IDEA 平台句柄。 */
class RemoteAstLanguage private constructor() : Language(ID) {
    companion object {
        // 独立 ID：不能与旧架构 RemoteLanguage("RemotePSI") 冲突——本阶段两套并存。
        const val ID = "RemotePSI.Native"
        @JvmField val INSTANCE = RemoteAstLanguage()
    }
    override fun getDisplayName(): String = "Remote PSI (Go-driven)"
}

/**
 * 通用 IElementType：持有 Go 协议给出的名字 + 是否为叶子 token。
 * 复用 IDEA 内置 WHITE_SPACE/BAD_CHARACTER/ERROR_ELEMENT，让 PsiBuilder 的
 * 跳过语义与原生 parser 完全一致。
 */
class RemoteElementType internal constructor(
    val nodeName: String,
    val isToken: Boolean
) : IElementType(nodeName, RemoteAstLanguage.INSTANCE)

/** 通用元素类型工厂与全局单例，供协议解析与 ParserDefinition 共用。 */
object RemoteElementTypes {
    /** 文件根节点类型（全局单例，稳定）。 */
    val FILE: IFileElementType = IFileElementType(RemoteAstLanguage.INSTANCE)

    private val cache = ConcurrentHashMap<String, IElementType>()

    /** 复合节点类型：按 Go 事件 typeName 惰性创建并缓存。 */
    @JvmStatic
    fun composite(name: String): IElementType = when (name) {
        "SIMPLE_FILE", "FILE" -> FILE
        else -> cache.computeIfAbsent("C:$name") { RemoteElementType(name, false) }
    }

    /** 叶子 token 类型：内置类型复用 IDEA 常量，其余按名字缓存。 */
    @JvmStatic
    fun token(name: String): IElementType = when (name) {
        "WHITE_SPACE" -> TokenType.WHITE_SPACE
        "BAD_CHARACTER" -> TokenType.BAD_CHARACTER
        "ERROR_ELEMENT" -> TokenType.ERROR_ELEMENT
        else -> cache.computeIfAbsent("T:$name") { RemoteElementType(name, true) }
    }

    /** 协议类型解析入口：按 (名字, 是否 token) 返回稳定实例。 */
    @JvmStatic
    fun of(name: String, isToken: Boolean): IElementType =
        if (isToken) token(name) else composite(name)

    /** name 中含 COMMENT 的 token 类型集合——供 ParserDefinition.getCommentTokens。 */
    @JvmStatic
    fun commentTokens(): TokenSet {
        val found = cache.entries
            .filter { it.key.startsWith("T:") && it.key.contains("COMMENT") }
            .map { it.value }
            .toTypedArray()
        return if (found.isEmpty()) TokenSet.EMPTY else TokenSet.create(*found)
    }
}
