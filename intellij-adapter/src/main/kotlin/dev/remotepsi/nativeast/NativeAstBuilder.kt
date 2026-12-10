// 生产版建树入口（零语言语义）。
//
// 职责（docs/18 + 硬切 docs/19）：把 Go/Rust 的树数据 → IDEA 原生 PSI 树 → 分配稳定 id → 绑定 byId 服务。
//
//   数据源（二选一）：
//     (a) emitbuild 的 SRC/TOK/EVT 文本协议 → buildFromProtocol（对象集合，调试/测试）
//     (b) Snapshot 节点表（生产路径）      → buildFromSnapshot（紧凑 primitive 数组）
//   两者统一为 TokenSource + EventSource → 通用 Lexer/Parser → PsiBuilder → 原生 PsiFile
//   → RealPsiByIdExecutor 对真实树做 AST 前序 id 绑定 → ByidTreeService.bind(documentId, psiFile)
//
// 语言统一：原生树绑定 RemoteLanguage("RemotePSI")，与 plugin.xml 11 个扩展点对齐。
// 递归防护：createFileFromText 会再次触发注册在 RemotePSI 的 FileViewProviderFactory；
//   BUILDING ThreadLocal 标志让 Factory 在内部建树期返回默认 Provider，递归自然断开。
package dev.remotepsi.nativeast

import com.intellij.lang.ASTNode
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import dev.remotepsi.psi.ByidTreeService
import dev.remotepsi.psi.RemoteFileType
import org.intellij.sdk.language.semantic.RealPsiByIdExecutor
import org.jetbrains.annotations.NotNull
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** 建树期上下文：源码 + token/事件数据源 + 本轮 parser 实例（读 token 失配数）。 */
private class BuildContext(
    val src: String,
    val tokens: TokenSource,
    val events: EventSource,
    var parser: EventDrivenPsiParser? = null
) {
    companion object {
        /** 文本协议（对象集合）→ 上下文。 */
        @JvmStatic
        fun fromProtocol(p: BuildProtocol): BuildContext =
            BuildContext(p.src, ListTokenSource(p.tokens), ListEventSource(p.events))

        /** 紧凑协议（primitive 数组）→ 上下文。 */
        @JvmStatic
        fun fromCompact(c: CompactBuildProtocol): BuildContext =
            BuildContext(c.src, CompactTokenSource(c), CompactEventSource(c))
    }
}

/** 建树期 ThreadLocal：ParserDefinition 与 Builder 共用，全在同一调用栈 set/remove。 */
private object BuildContextHolder {
    val CURRENT = ThreadLocal<BuildContext>()
    /** 内部建树期标志：Factory 见到 true 就直接返回 null，避免 createFileFromText 递归。 */
    val BUILDING = ThreadLocal.withInitial { false }
}

/** 通用 ParserDefinition：lexer/parser 从 ThreadLocal 的数据源取，零语言语义。 */
private class RemoteAstParserDefinition : ParserDefinition {
    private fun ctx(): BuildContext = BuildContextHolder.CURRENT.get() ?: error("no build protocol in context")

    override fun createLexer(project: Project): Lexer = ProtocolTokenLexer(ctx().tokens)

    override fun createParser(project: Project): PsiParser {
        val p = EventDrivenPsiParser(ctx().events)
        ctx().parser = p
        return p
    }

    override fun getFileNodeType(): IFileElementType = RemoteElementTypes.FILE
    override fun getCommentTokens(): TokenSet = RemoteElementTypes.commentTokens()
    override fun getStringLiteralElements(): TokenSet = TokenSet.EMPTY

    override fun createFile(@NotNull viewProvider: FileViewProvider): PsiFile =
        RemoteAstPsiFile(viewProvider)

    override fun createElement(@NotNull node: ASTNode): PsiElement =
        com.intellij.extapi.psi.ASTWrapperPsiElement(node)

    override fun spaceExistanceTypeBetweenTokens(l: ASTNode?, r: ASTNode?): ParserDefinition.SpaceRequirements =
        ParserDefinition.SpaceRequirements.MAY
}

/** 通用 PsiFile：语言统一为 RemoteLanguage("RemotePSI")，零语言扩展方法。 */
class RemoteAstPsiFile(@NotNull viewProvider: FileViewProvider) :
    com.intellij.extapi.psi.PsiFileBase(viewProvider, RemoteLang.INSTANCE) {
    override fun getFileType() = RemoteFileType.INSTANCE
}

/** 建树结果（普通 val 生成 Java getXxx()，便于 Java 测试/调用方消费）。 */
class NativeBuildResult(
    val documentId: Long,
    val rootId: Long,
    val nodeCount: Int,
    val mismatchCount: Int,
    val psiFile: PsiFile
)

/**
 * 生产版建树服务（applicationService 入口）。
 *
 * 用 [getInstance] 获取真实实例；[buildFromFile] 读 /dev/shm 协议文件建树并绑定 byId 服务；
 * [buildFromProtocol] 直接吃协议字符串；[buildFromSnapshot] 从 Snapshot 节点表建树（生产路径）。
 * Project 由调用方显式传入——production 由文档管理器提供，测试由 BasePlatformTestCase.getProject() 提供。
 */
class NativeAstBuilder {

    companion object {
        private val DEF = RemoteAstParserDefinition()
        /** 注册状态必须全局唯一：addExplicitExtension 是平台全局扩展点，
         *  实例级 flag 会让 service 实例与 FALLBACK 实例各自重复注册（评审 P1）。 */
        private val REGISTERED = AtomicBoolean(false)

        /** 容器未注册 applicationService 时的 fallback（测试/轻量环境）。 */
        private val FALLBACK = NativeAstBuilder()

        @JvmStatic
        fun getInstance(): NativeAstBuilder = try {
            ApplicationManager.getApplication().getService(NativeAstBuilder::class.java) ?: FALLBACK
        } catch (t: Throwable) {
            FALLBACK
        }

        /** Factory 在建树内部被重入时查询此标志，返回 true 表示应走平台默认路径。 */
        @JvmStatic
        fun isBuilding(): Boolean = BuildContextHolder.BUILDING.get()
    }

    /** 幂等注册通用 ParserDefinition 到统一语言 RemoteLanguage（跨所有实例全局一次）。 */
    private fun ensureRegistered() {
        if (REGISTERED.compareAndSet(false, true)) {
            val existing = LanguageParserDefinitions.INSTANCE.forLanguage(RemoteLang.INSTANCE)
            if (existing !== DEF) {
                LanguageParserDefinitions.INSTANCE.addExplicitExtension(RemoteLang.INSTANCE, DEF)
            }
        }
    }

    /** 从 /dev/shm 协议文件建树并绑定。 */
    @JvmOverloads
    fun buildFromFile(
        project: Project, documentId: Long, path: Path, treeService: ByidTreeService,
        fileName: String = "native.rpsi"
    ): NativeBuildResult {
        val text = String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        return buildFromProtocol(project, documentId, text, treeService, fileName)
    }

    /** 直接吃协议字符串建树并绑定（文本协议对象路径，调试/测试）。 */
    @JvmOverloads
    fun buildFromProtocol(
        project: Project, documentId: Long, protocolText: String, treeService: ByidTreeService,
        fileName: String = "native.rpsi"
    ): NativeBuildResult {
        val protocol = BuildProtocol.parse(protocolText)
        return buildAndBind(project, documentId, BuildContext.fromProtocol(protocol), treeService, fileName)
    }

    /** 从 Snapshot 节点表建树并绑定（生产路径：紧凑 primitive 数组，低分配）。 */
    @JvmOverloads
    fun buildFromSnapshot(
        project: Project, documentId: Long, reader: dev.remotepsi.reader.SnapshotReader,
        treeService: ByidTreeService, fileName: String = "native.rpsi"
    ): NativeBuildResult {
        val compact = SnapshotTreeBuilder.toCompact(reader)
        return buildAndBind(project, documentId, BuildContext.fromCompact(compact), treeService, fileName, reader)
    }

    /** 基准对比专用：走旧对象化协议路径（toProtocol），不供生产使用。 */
    @JvmOverloads
    fun buildFromSnapshotLegacy(
        project: Project, documentId: Long, reader: dev.remotepsi.reader.SnapshotReader,
        treeService: ByidTreeService, fileName: String = "native.rpsi"
    ): NativeBuildResult {
        val protocol = SnapshotTreeBuilder.toProtocol(reader)
        return buildAndBind(project, documentId, BuildContext.fromProtocol(protocol), treeService, fileName, reader)
    }

    /** 纯建树（不绑定）：供 FileViewProvider 复用，协议对象 → 原生 PsiFile。 */
    fun buildTree(project: Project, protocol: BuildProtocol, fileName: String): PsiFile =
        buildTreeDetailed(project, BuildContext.fromProtocol(protocol), fileName).psiFile

    /** 建树详情：原生 PsiFile + token 失配数。 */
    private data class BuiltTree(val psiFile: PsiFile, val mismatch: Int)

    private fun buildTreeDetailed(project: Project, ctx: BuildContext, fileName: String): BuiltTree {
        ensureRegistered()
        BuildContextHolder.BUILDING.set(true)
        try {
            BuildContextHolder.CURRENT.set(ctx)
            val psiFile = PsiFileFactory.getInstance(project)
                .createFileFromText(fileName, RemoteFileType.INSTANCE, ctx.src)
            return BuiltTree(psiFile, ctx.parser?.mismatchCount ?: -1)
        } finally {
            BuildContextHolder.CURRENT.remove()
            BuildContextHolder.BUILDING.remove()
        }
    }

    /** 建树 + 分配 id + 绑定 byId 服务。 */
    private fun buildAndBind(
        project: Project, documentId: Long, ctx: BuildContext,
        treeService: ByidTreeService, fileName: String,
        reader: dev.remotepsi.reader.SnapshotReader? = null
    ): NativeBuildResult {
        val built = buildTreeDetailed(project, ctx, fileName)
        val psiFile = built.psiFile

        // 节点数：读锁内用一个独立 registry 对真实树做前序索引（与 executor 内部同逻辑）。
        val nodeCount = ApplicationManager.getApplication().runReadAction<Int> {
            val reg = org.intellij.sdk.language.semantic.PsiHandleRegistry()
            reg.indexTree(psiFile)
            reg.size()
        }
        // 绑定 byId 服务：传 reader 时对外 id 统一为 Snapshot nodeId；无 reader 时为前序 index。
        val rootId = treeService.bind(documentId, psiFile, reader)
        return NativeBuildResult(documentId, rootId, nodeCount, built.mismatch, psiFile)
    }
}
