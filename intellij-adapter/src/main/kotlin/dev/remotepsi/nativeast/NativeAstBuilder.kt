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
// 生命周期（评审 P0）：生产路径的 PsiFile 必须由 FileViewProvider 自己通过
//   ParserDefinition.createFile(this) 建出——即 provider.getPsi(lang)——这样 PsiFile.getViewProvider()
//   天然指向该 provider、VirtualFile/Document 一致。不再绕 PsiFileFactory.createFileFromText
//   （它会自建 SingleRootFileViewProvider，导致 file 绑到错误 provider、getVirtualFile()==null）。
//
// 语言统一：原生树绑定 RemoteLanguage("RemotePSI")，与 plugin.xml 11 个扩展点对齐。
// 递归防护：ParserDefinition 的 lazy 建树仍可能触发 FileViewProviderFactory；BUILDING ThreadLocal
//   让 Factory 在建树期返回默认 Provider，递归自然断开。
package dev.remotepsi.nativeast

import com.intellij.lang.ASTNode
import com.intellij.lang.LanguageParserDefinitions
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import com.intellij.testFramework.LightVirtualFile
import dev.remotepsi.psi.ByidTreeService
import dev.remotepsi.psi.NativeFileViewProvider
import dev.remotepsi.psi.RemoteFileType
import dev.remotepsi.psi.SemanticRpcClient
import org.intellij.sdk.language.semantic.RealPsiByIdExecutor
import org.jetbrains.annotations.NotNull
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** 建树期上下文：源码 + token/事件数据源 + 本轮 parser 实例（读 token 失配数）。
 *  公开可见：NativeFileViewProvider.clone/createCopy 需持有同一 ctx 重建。 */
class BuildContext(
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
object BuildContextHolder {
    val CURRENT = ThreadLocal<BuildContext>()
    /** 内部建树期标志：Factory 见到 true 就直接返回默认 Provider，避免重入。 */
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
    /**
     * 委托 provider 的 FileType，让 [dev.remotepsi.psi.GxFileType(.gx)] 与
     * [dev.remotepsi.psi.RemoteFileType(.rpsi)] 按真实 VirtualFile 各自报告正确类型。
     * 语言仍是同一个 RemotePSI 单例——FileType 更具体、Language 保持一致。
     * provider 的 FileType 由平台按 VirtualFile 扩展名/显式 fileType 派生，
     * 单测里 LightVirtualFile 显式传入的类型同样经此透出。
     */
    override fun getFileType() = viewProvider.fileType
}

/** 建树结果（普通 val 生成 Java getXxx()，便于 Java 测试/调用方消费）。 */
class NativeBuildResult(
    val documentId: Long,
    val rootId: Long,
    val nodeCount: Int,
    val mismatchCount: Int,
    val psiFile: PsiFile,
    /** 建出 psiFile 的 provider；生产路径为 NativeFileViewProvider，供 Factory 直接返回。 */
    val provider: FileViewProvider? = null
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

        /**
         * 在给定 provider 上触发 PsiBuilder 建树（provider.getPsi 触发 createFile(this)，
         * getNode() 触发 lazy calcTreeElement → ParserDefinition.createParser/createLexer 从 ThreadLocal 取 ctx）。
         * 供 NativeFileViewProvider 的 clone/createCopy 复用同一 ctx 重建。
         */
        @JvmStatic
        fun buildFileIn(provider: NativeFileViewProvider, ctx: BuildContext) {
            BuildContextHolder.BUILDING.set(true)
            try {
                BuildContextHolder.CURRENT.set(ctx)
                // BUG-3：走 protected getPsiInner（只读建树），不用 public getPsi()——
                // 后者内部调用 FileManager.setViewProvider（写操作），factory 在后台线程
                // ReadAction（PsiDirectory.processChildren）里触发时会抛
                // "Write access is allowed inside write-action only"，中断目录遍历。
                val file = provider.getBuildPsi() ?: return
                // PsiFile 的树是 lazy 解析的：getNode() 只拿到 LazyParseableElement 根，
                // 真正的 parse 在首次访问子节点时触发（ParserDefinition.createLexer/createParser
                // 依赖 ThreadLocal ctx）。必须在 ctx 有效期内强制遍历整棵树，否则后续
                // countNodes/indexTree 首次访问时 ctx 已移除 → "no build protocol in context"。
                forceParse(file.node)
            } finally {
                BuildContextHolder.CURRENT.remove()
                BuildContextHolder.BUILDING.remove()
            }
        }

        /** 递归访问 ASTNode 子节点，强制所有 lazy element 完成解析。 */
        private fun forceParse(node: com.intellij.lang.ASTNode) {
            var c = node.firstChildNode
            while (c != null) {
                forceParse(c)
                c = c.treeNext
            }
        }

        /** 从 reader 重建建树上下文（clone/createCopy 用；reader 数据源可重复消费）。 */
        @JvmStatic
        fun contextOf(reader: dev.remotepsi.reader.SnapshotReader): BuildContext =
            BuildContext.fromCompact(SnapshotTreeBuilder.toCompact(reader))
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

    /**
     * 从 Snapshot 节点表建树并绑定（生产路径：紧凑 primitive 数组，低分配）。
     * PsiFile 由真实 VirtualFile 上的 NativeFileViewProvider 建出——双向链接正确。
     */
    @JvmOverloads
    fun buildFromSnapshot(
        project: Project, documentId: Long, reader: dev.remotepsi.reader.SnapshotReader,
        treeService: ByidTreeService, fileName: String = "native.rpsi",
        virtualFile: VirtualFile? = null, rpc: SemanticRpcClient = SemanticRpcClient.NOOP
    ): NativeBuildResult {
        val ctx = BuildContext.fromCompact(SnapshotTreeBuilder.toCompact(reader))
        val vf = virtualFile ?: LightVirtualFile(fileName, RemoteFileType.INSTANCE, ctx.src)
        return buildAndBindInProvider(project, documentId, ctx, vf, treeService, fileName, reader, rpc)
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

    /**
     * 文本协议路径建树（调试/测试）：经 createFileFromText，内部自建 SingleRoot provider。
     * 生产路径不用本方法——见 buildAndBindInProvider。
     */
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

    /** 文本协议路径：建树 + 分配 id + 绑定 byId 服务。 */
    private fun buildAndBind(
        project: Project, documentId: Long, ctx: BuildContext,
        treeService: ByidTreeService, fileName: String,
        reader: dev.remotepsi.reader.SnapshotReader? = null
    ): NativeBuildResult {
        val built = buildTreeDetailed(project, ctx, fileName)
        val psiFile = built.psiFile
        val nodeCount = countNodes(psiFile)
        val rootId = treeService.bind(documentId, psiFile, reader)
        return NativeBuildResult(documentId, rootId, nodeCount, built.mismatch, psiFile)
    }

    /** 生产路径：在真实 provider 上建树 + 绑定 byId 服务，返回带 provider 的结果。 */
    private fun buildAndBindInProvider(
        project: Project, documentId: Long, ctx: BuildContext, vf: VirtualFile,
        treeService: ByidTreeService, fileName: String,
        reader: dev.remotepsi.reader.SnapshotReader, rpc: SemanticRpcClient
    ): NativeBuildResult {
        ensureRegistered()
        val provider = NativeFileViewProvider(PsiManager.getInstance(project), vf, false, RemoteLang.INSTANCE, reader, rpc)
        buildFileIn(provider, ctx)
        // 同 BUG-3：只读取回已建好的 PsiFile，避免 public getPsi() 的 setViewProvider 写。
        val psiFile = provider.getBuildPsi()
            ?: throw IllegalStateException("NativeAstBuilder: provider produced no PsiFile for $fileName")
        val nodeCount = countNodes(psiFile)
        val rootId = treeService.bind(documentId, psiFile, reader)
        return NativeBuildResult(documentId, rootId, nodeCount, ctx.parser?.mismatchCount ?: -1, psiFile, provider)
    }

    /** 读锁内对真实树做前序索引计数。 */
    private fun countNodes(psiFile: PsiFile): Int =
        ApplicationManager.getApplication().runReadAction<Int> {
            val reg = org.intellij.sdk.language.semantic.PsiHandleRegistry()
            reg.indexTree(psiFile)
            reg.size()
        }
}
