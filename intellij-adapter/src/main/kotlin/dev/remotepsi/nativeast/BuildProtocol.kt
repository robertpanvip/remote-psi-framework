// 构建协议解析（生产版，零语言语义）。
//
// Go/Rust 语言服务输出面向机器与调试两用的文本协议（每行一条，TAB 分隔）：
//   SRC\t<base64(UTF-8 source)>
//   TOK\t<index>\t<elementType>\t<startUTF16>\t<endUTF16>
//   EVT\tSTART|ADV|END\t<elementType>\t<startUTF16>\t<endUTF16>
// 本类把它解析成内存模型，elementType 按名字动态解析为通用 IElementType。
// 不做任何语言判断——节点类型是复合还是 token 完全由 TOK/EVT 行的位置决定：
//   - TOK 行 = 叶子 token（isToken=true）
//   - EVT 的 START/END = 复合节点（isToken=false）
//   - EVT 的 ADV = 消费一个 token，其类型由当前 Lexer 指针给出（无需此处解析类型）
package dev.remotepsi.nativeast

import com.intellij.psi.tree.IElementType
import java.nio.charset.StandardCharsets
import java.util.Base64

/** 协议中的一个 token。 */
class ProtocolToken(
    @JvmField val type: IElementType,
    @JvmField val start: Int,
    @JvmField val end: Int
)

/** 事件种类。 */
enum class EventKind { START, ADV, END }

/** 协议中的一个语法事件。 */
class BuildEvent(
    @JvmField val kind: EventKind,
    @JvmField val typeName: String,
    @JvmField val start: Int,
    @JvmField val end: Int
)

/** 一棵完整的构建协议：源码 + token 流 + 语法事件流。 */
class BuildProtocol private constructor(
    @JvmField val src: String,
    @JvmField val tokens: List<ProtocolToken>,
    @JvmField val events: List<BuildEvent>
) {
    companion object {
        /** 直接从内存模型构造（SnapshotTreeBuilder 用；绕过文本协议编解码）。 */
        @JvmStatic
        fun create(src: String, tokens: List<ProtocolToken>, events: List<BuildEvent>): BuildProtocol =
            BuildProtocol(src, tokens, events)

        @JvmStatic
        fun parse(text: String): BuildProtocol {
            var src: String? = null
            val tokens = ArrayList<ProtocolToken>()
            val events = ArrayList<BuildEvent>()
            for (line in text.split("\n")) {
                if (line.isEmpty()) continue
                // 用 Java String.split(regex, limit) 保留尾部空字段（Kotlin split 的 limit 不接受 -1）。
                val jline: java.lang.String = java.lang.String(line)
                val f: Array<String> = jline.split("\t", -1)
                when (f[0]) {
                    "SRC" -> src = String(Base64.getDecoder().decode(f[1]), StandardCharsets.UTF_8)
                    "TOK" -> {
                        // TOK\t<index>\t<type>\t<start>\t<end>
                        require(f.size >= 5) { "bad TOK line: $line" }
                        val type = RemoteElementTypes.token(f[2])
                        tokens.add(ProtocolToken(type, f[3].toInt(), f[4].toInt()))
                    }
                    "EVT" -> {
                        // EVT\t<kind>\t<type>\t<start>\t<end>
                        require(f.size >= 5) { "bad EVT line: $line" }
                        events.add(BuildEvent(
                            EventKind.valueOf(f[1]), f[2], f[3].toInt(), f[4].toInt()))
                    }
                    // BEGIN/END 是 batch 模式的分隔标记，生产入口一次只处理一个协议单元，忽略。
                    "BEGIN", "END" -> Unit
                    else -> throw IllegalArgumentException("bad protocol line: $line")
                }
            }
            return BuildProtocol(src ?: throw IllegalArgumentException("missing SRC in protocol"),
                tokens, events)
        }
    }
}
