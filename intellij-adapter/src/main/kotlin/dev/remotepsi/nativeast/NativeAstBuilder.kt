// 生产版建树入口（零语言语义）。
//
// 职责（docs/18）：把 Go/Rust 构建协议 → IDEA 原生 PSI 树 → 分配稳定 id → 绑定 byId 服务。
//
//   Go emitbuild ──[SRC/TOK/EVT 协议, /dev/shm]──> NativeAstBuilder.buildFromFile
//     → 通用 Lexer/Parser（协议驱动，不执行语言词法/语法）
//     → PsiFileFactory.createFileFromText → 原生 PsiFile
//     → RealPsiByIdExecutor 对真实树做 AST 前序 id 绑定
//     → ByidTreeService.bind(documentId, psiFile)
//
// 并发模型：ParserDefinition 按 Language 全局注册一次（ensureRegistered 幂等）；
// 协议经 ThreadLocal 传给 createLexer/createParser，build() 内 set→create→remove 全在
// 同一调用栈同步完成，不同线程各有独立 ThreadLocal，无交错。消除了 test Fixture 里
// "外部显式 set/remove" 的脆弱性，且不需要 FileViewProvider 参与。
//
// FileViewProvider 暂不切换（能力先行、最后切换，docs/18 §1）：本入口产出的原生树独立
// 供 byId 服务使用，现有 RemotePsiFile 影子 PSI 与 11 扩展点保持不动。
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
import org.intellij.sdk.language.semantic.RealPsiByIdExecutor
import org.jetbrains.annotations.NotNull
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** 建树期上下文：协议 + 本轮 parser 实例（读 token 失配数）。 */
private class BuildContext(val protocol: BuildProtocol, var parser: EventDrivenPsiParser? = null)

/** 建树期 ThreadLocal：ParserDefinition 与 Builder 共用，全在同一调用栈 set/remove。 */
private object BuildContextHolder {
    val CURRENT = ThreadLocal<BuildContext>()
}

/** 通用 ParserDefinition：lexer/parser 从 ThreadLocal 的协议取，零语言语义。 */
private class RemoteAstParserDefinition : ParserDefinition {
    private fun ctx(): BuildContext = BuildContextHolder.CURRENT.get() ?: error("no build protocol in context")

    override fun createLexer(project: Project): Lexer = ProtocolTokenLexer(ctx().protocol.tokens)

    override fun createParser(project: Project): PsiParser {
        val p = EventDrivenPsiParser(ctx().protocol.events)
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

/** 通用 PsiFile：语言为 RemoteAstLanguage，零语言扩展方法。 */
class RemoteAstPsiFile(@NotNull viewProvider: FileViewProvider) :
    com.intellij.extapi.psi.PsiFileBase(viewProvider, RemoteAstLanguage.INSTANCE) {
    override fun getFileType() = RemoteAstFileType.INSTANCE
}

/** 通用 FileType：绑定 RemoteAstLanguage。 */
class RemoteAstFileType private constructor() :
    com.intellij.openapi.fileTypes.LanguageFileType(RemoteAstLanguage.INSTANCE) {
    companion object { @JvmField val INSTANCE = RemoteAstFileType() }
    override fun getName() = "RemotePSI.Native"
    override fun getDescription() = "Go-driven native PSI tree"
    override fun getDefaultExtension() = "rpsn"
    override fun getIcon() = null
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
 * [buildFromProtocol] 直接吃协议字符串（测试/进程内驱动）。Project 由调用方显式传入——
 * production 由文档管理器提供，测试由 BasePlatformTestCase.getProject() 提供。
 */
class NativeAstBuilder {
    private val registered = AtomicBoolean(false)

    companion object {
        private val DEF = RemoteAstParserDefinition()

        @JvmStatic
        fun getInstance(): NativeAstBuilder =
            ApplicationManager.getApplication().getService(NativeAstBuilder::class.java)
    }

    /** 幂等注册通用 ParserDefinition 到 RemoteAstLanguage（全局一次）。 */
    private fun ensureRegistered() {
        if (registered.compareAndSet(false, true)) {
            LanguageParserDefinitions.INSTANCE.addExplicitExtension(RemoteAstLanguage.INSTANCE, DEF)
        }
    }

    /** 从 /dev/shm 协议文件建树并绑定。 */
    @JvmOverloads
    fun buildFromFile(
        project: Project, documentId: Long, path: Path, treeService: ByidTreeService,
        fileName: String = "native.rpsn"
    ): NativeBuildResult {
        val text = String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        return buildFromProtocol(project, documentId, text, treeService, fileName)
    }

    /**
     * 直接吃协议字符串建树并绑定。
     * [treeService] 显式传入而非内部 getInstance——production 由插件取 applicationService，
     * 测试可传直接 new 的实例（与 ByidTreeServiceTest 一致），不依赖 IDEA 容器加载 plugin.xml。
     */
    @JvmOverloads
    fun buildFromProtocol(
        project: Project, documentId: Long, protocolText: String, treeService: ByidTreeService,
        fileName: String = "native.rpsn"
    ): NativeBuildResult {
        ensureRegistered()
        val protocol = BuildProtocol.parse(protocolText)
        val ctx = BuildContext(protocol)
        val psiFile = try {
            BuildContextHolder.CURRENT.set(ctx)
            PsiFileFactory.getInstance(project)
                .createFileFromText(fileName, RemoteAstFileType.INSTANCE, protocol.src)
        } finally {
            BuildContextHolder.CURRENT.remove()
        }

        // 节点数：读锁内用一个独立 registry 对真实树做前序索引（与 executor 内部同逻辑）。
        val nodeCount = ApplicationManager.getApplication().runReadAction<Int> {
            val reg = org.intellij.sdk.language.semantic.PsiHandleRegistry()
            reg.indexTree(psiFile)
            reg.size()
        }
        // 绑定 byId 服务：executor 内部对真实树做 AST 前序 id 绑定（根 id 固定 0）。
        val rootId = treeService.bind(documentId, psiFile)
        return NativeBuildResult(
            documentId, rootId, nodeCount, ctx.parser?.mismatchCount ?: -1, psiFile
        )
    }
}
