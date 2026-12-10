package dev.remotepsi.psi;

import com.intellij.lang.Language;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.FileViewProviderFactory;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 平台 FileViewProviderFactory 扩展实现（硬切后唯一树源）。
 *
 * <p>打开 .rpsi 文件时：
 * <ol>
 *   <li>若文件已通过 {@link RemotePsiBridge#bind} 绑定，直接用该 Snapshot（测试/显式装配路径）；</li>
 *   <li>否则按约定自动绑定（生产 lazy 入口，见 {@link #autoBind}）：
 *       文件名 {@code doc-<documentId>.rpsi} → documentId，快照目录取最新
 *       {@code snapshot-<N>.bin}。</li>
 * </ol>
 * 未命中约定返回 null，交平台默认 Provider，避免劫持其他文件。
 *
 * <p>原生建树经 {@code PsiFileFactory.createFileFromText} 会再次触发本 Factory
 * （同一语言 RemotePSI）——{@link NativeAstBuilder#isBuilding()} 标志让重入返回 null，
 * 递归断在平台默认建树路径。
 */
public final class RemoteFileViewProviderFactory implements FileViewProviderFactory {

    private static final Pattern DOC_NAME = Pattern.compile("^doc-(\\d+)\\.rpsi$");
    /** 快照根目录：系统属性 rpsi.snapshot.dir 可覆盖，默认 /dev/shm/remotepsi。 */
    private static final String SNAPSHOT_DIR_PROP = "rpsi.snapshot.dir";
    private static final String DEFAULT_SNAPSHOT_DIR = "/dev/shm/remotepsi";

    @Override
    public FileViewProvider createFileViewProvider(@NotNull VirtualFile file,
                                                   @NotNull Language language,
                                                   @NotNull PsiManager manager,
                                                   boolean eventSystemEnabled) {
        // 内部建树重入：返回 null 走平台默认建树路径，避免无限递归。
        if (NativeAstBuilder.isBuilding()) return null;

        Project project = manager.getProject();
        RemotePsiBridge.Binding binding = RemotePsiBridge.get(project).binding(file);
        if (binding == null) {
            // 生产 lazy 入口：按文件名约定自动绑定；失败则不接管。
            binding = autoBind(project, file);
            if (binding == null) return null;
        }

        SnapshotReader reader = binding.reader();
        long documentId = reader.documentId;
        NativeAstBuilder builder = NativeAstBuilder.getInstance();
        // 生产路径：在真实 VirtualFile 上建树，provider 由 Builder 一并返回。
        // PsiFile 由该 provider 通过 ParserDefinition.createFile(this) 建出——
        // getViewProvider()/getVirtualFile() 天然一致（评审 P0 双向链接修复）。
        NativeBuildResult built = builder.buildFromSnapshot(
                project, documentId, reader, ByidTreeService.getInstance(), file.getName(),
                file, binding.rpc());
        PsiFile nativeFile = built.getPsiFile();
        // 注入语义上下文：扩展点统一经 RemotePsiContext.of(file) 取 reader/rpc，
        // 彻底替代旧影子 PSI 的 getFactory()。
        RemotePsiContext.attach(nativeFile, new RemotePsiContext(reader, binding.rpc(), documentId));
        dev.remotepsi.nativeast.NativeTreeIndexer.attach(nativeFile, reader);

        // 阶段 3：登记换代会话并采纳已建好的原生树（避免打开时二次建树）。
        // 会话接管文档编辑 → 异步重解析 → 新 Snapshot → 原生 AST 换代；
        // 后端 Runtime 未装配时为只读模式（编辑进 DIRTY，不发跨进程请求）。
        NativePsiSessions.getInstance().register(documentId, project, file, nativeFile, reader,
                binding.rpc(), ByidTreeService.getInstance());

        FileViewProvider provider = built.getProvider();
        if (provider == null) {
            // 生产路径必带 provider（buildAndBindInProvider 构造）；缺失说明契约被破坏，
            // 快速失败而非静默返回一个未建树的坏 provider（评审 P1「不静默降级」精神）。
            throw new IllegalStateException(
                    "buildFromSnapshot returned no FileViewProvider for " + file.getName());
        }
        return provider;
    }

    /**
     * 生产 lazy 绑定：从文件名解析 documentId，从快照目录取该文档最新的 snapshot，
     * open reader 并 bind 到 VirtualFile。返回 null 表示不符合约定或找不到快照。
     */
    private @Nullable RemotePsiBridge.Binding autoBind(@NotNull Project project, @NotNull VirtualFile file) {
        Matcher m = DOC_NAME.matcher(file.getName());
        if (!m.matches()) return null;
        long documentId;
        try {
            documentId = Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return null;
        }

        String dir = System.getProperty(SNAPSHOT_DIR_PROP, DEFAULT_SNAPSHOT_DIR);
        Path snapDir = Paths.get(dir);
        if (!Files.isDirectory(snapDir)) return null;

        // 找该 documentId 的最新 snapshot-<N>.bin：先按 header 的 documentId 过滤，
        // 再在「同文档」内取最大序号。不能先取目录全局最新再校验——那样当最新快照
        // 属于别的文档时，即使本文档存在更旧的合法快照也会被错误放弃（评审 P1-1）。
        Path latest = SnapshotReader.latestFor(snapDir, documentId);
        if (latest == null) return null;

        SnapshotReader reader;
        try {
            reader = SnapshotReader.open(latest);
        } catch (IOException e) {
            return null;
        }
        // 身份校验：快照的 documentId 必须与文件名解析值一致，否则不接管。
        if (reader.documentId != documentId) {
            try { reader.close(); } catch (IOException ignored) { }
            return null;
        }

        // 生产语义装配：若配置了 tsgo 后端，注入真实 rpc 并后台预取（hover/tokens/诊断），
        // 使 IDE 的 hover/补全/诊断/语义高亮拿到真实 quickInfo；未配置时保持 NOOP 零副作用。
        SemanticRpcClient rpc = SemanticRpcClient.NOOP;
        TsgoSemanticService tsgo = TsgoSemanticService.getInstance();
        if (tsgo.getEnabled()) {
            SemanticRpcClient real = tsgo.rpc(documentId);
            if (real != null) {
                rpc = real;
                String uri = file.getUrl();
                tsgo.ensureOpenAndPrefetch(documentId, uri, reader.sourceText().toString(),
                        reader.snapshotId, reader.documentVersion);
            }
        }
        return RemotePsiBridge.get(project).bind(file, reader, rpc);
    }
}
