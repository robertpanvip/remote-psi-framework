package dev.remotepsi.psi;

import dev.remotepsi.lifecycle.SnapshotLifecycle;
import dev.remotepsi.reader.SnapshotReader;
import dev.remotepsi.runtime.SnapshotSource;
import dev.remotepsi.runtime.RuntimeSupport;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Document / PSI / Snapshot 版本一致性状态机（整改 P0-1）。
 *
 * <p>状态流转（每个 documentId 一份）：
 * <pre>
 *   CURRENT ──edit(documentVersion++)──▶ DIRTY
 *      ▲                                   │ requestParse(documentVersion)
 *      │                                   ▼
 *      └────── SWITCHING ◀── onSnapshotReady(documentVersion, snapshotId, path)
 *                 │ 只有 documentVersion == 当前值才切换；过期结果丢弃（A1）
 *                 └─ psiGeneration++ ──▶ CURRENT
 * </pre>
 *
 * <p>关键契约：
 * <ul>
 *   <li><b>版本单调</b>：documentVersion 只增不减；Snapshot 携带的 documentVersion
 *       必须 == 当前值才被接受（乱序/迟到结果一律丢弃，绝不让旧版本覆盖新版本）。</li>
 *   <li><b>PSI 不可变绑定</b>：每次切换产生新的 {@link RemotePsiFactory}/{@link RemotePsiFile}
 *       （新 generation）；旧 PSI 对象继续指向旧 Snapshot——绝不重指向、绝不混用。
 *       旧 Snapshot 由租约（{@link #releaseSnapshot}）保活，释放后旧 PSI
 *       {@code isValid()} 变 false。</li>
 *   <li><b>显式切换边界</b>：SWITCHING 是唯一允许替换 current 指针的状态；
 *       切换在后台线程完成，不在 Read Action / EDT 内做任何等待。</li>
 *   <li><b>psiGeneration</b>：单调递增的切换序号，供调用方检测 PSI 换代。</li>
 * </ul>
 *
 * <p>线程模型：状态与指针的变更都受 {@link #lock} 保护（短临界区，无 I/O）；
 * 解析请求经 {@link ParseExecutor} 在外部线程执行，回调可能来自任意线程。
 */
public final class RemotePsiSession {

    /** 会话状态。 */
    public enum State { CURRENT, DIRTY, PARSING, SWITCHING }

    /**
     * 解析执行器抽象：发起一次重解析请求。
     * 实现方必须异步（不得在调用线程阻塞）；结果经
     * {@link #onSnapshotReady(long, long, Path)} 返回，且必须回带发起时的 documentVersion。
     */
    public interface ParseExecutor {
        /**
         * @param documentId     文档 ID
         * @param documentVersion 发起解析时的 Document 版本（必须随结果回传）
         * @param text           当前完整文本（全量重解析输入）
         */
        void requestParse(long documentId, long documentVersion, String text);
    }

    /** PSI 换代监听：在切换完成后（CURRENT）回调。 */
    public interface GenerationListener {
        void onSwitched(long documentId, long documentVersion, long snapshotId, long psiGeneration);
    }

    /** 一次解析请求的在途记录。 */
    private static final class PendingParse {
        final long documentVersion;
        PendingParse(long documentVersion) { this.documentVersion = documentVersion; }
    }

    private final long documentId;
    private final RemotePsiManager psiManager;
    private final SnapshotLifecycle lifecycle;   // 可为 null（纯本地模式）
    private final ParseExecutor parseExecutor;   // 可为 null（只读模式，不允许编辑）
    private final ReentrantLock lock = new ReentrantLock();

    // ---- 版本与状态（读多写少；status 字段整体在锁内变更，volatile 保证可见性） ----
    private volatile State state = State.CURRENT;
    private final AtomicLong documentVersion = new AtomicLong(-1); // -1 = 未绑定 Document
    private final AtomicLong psiGeneration = new AtomicLong(0);
    private volatile PendingParse pending;          // 在途解析（PARSING 态）
    private volatile RemotePsiFactory currentFactory;
    private volatile long currentSnapshotId;

    /** 已跟踪的旧 generation 工厂（含当前），租约释放前保持可访问。 */
    private final List<RemotePsiFactory> generations = new CopyOnWriteArrayList<>();
    private final List<GenerationListener> listeners = new CopyOnWriteArrayList<>();
    /** 过期解析结果计数（测试可观测）。 */
    private final AtomicLong staleParseDiscarded = new AtomicLong();
    /** 已丢弃的过期快照路径（供测试断言不覆盖新版本）。 */
    private final Map<Long, String> discardedByDv = new ConcurrentHashMap<>();

    public RemotePsiSession(long documentId, RemotePsiManager psiManager,
                            SnapshotLifecycle lifecycle, ParseExecutor parseExecutor) {
        this.documentId = documentId;
        this.psiManager = psiManager;
        this.lifecycle = lifecycle;
        this.parseExecutor = parseExecutor;
    }

    public long documentId() { return documentId; }
    public State state() { return state; }
    public long documentVersion() { return documentVersion.get(); }
    public long psiGeneration() { return psiGeneration.get(); }
    public long currentSnapshotId() { return currentSnapshotId; }
    public long staleParseDiscardedCount() { return staleParseDiscarded.get(); }

    /** 初始绑定：注册第一个 Snapshot 并把版本对齐到它携带的 documentVersion。 */
    public RemotePsiFile bindInitial(Path snapshotPath, String fileName) throws IOException {
        return bindInitial(new RuntimeSupport.FileSnapshotSource(snapshotPath), fileName);
    }

    /** 初始绑定（任意快照来源：文件或 shm arena slot）。 */
    public RemotePsiFile bindInitial(SnapshotSource source, String fileName) throws IOException {
        lock.lock();
        try {
            if (state != State.CURRENT || currentFactory != null) {
                throw new IllegalStateException("bindInitial requires fresh CURRENT session, state=" + state);
            }
        } finally {
            lock.unlock();
        }
        SnapshotReader reader = source.open();
        RemotePsiFile file = registerAccepted(reader, fileName);
        documentVersion.set(reader.documentVersion);
        return file;
    }

    /** 用已打开的 Reader 完成初始绑定（租约已由外部管理时使用）。 */
    public RemotePsiFile bindInitial(SnapshotReader reader, String fileName) {
        lock.lock();
        try {
            if (state != State.CURRENT || currentFactory != null) {
                throw new IllegalStateException("bindInitial requires fresh CURRENT session, state=" + state);
            }
        } finally {
            lock.unlock();
        }
        RemotePsiFile file = registerAccepted(reader, fileName);
        documentVersion.set(reader.documentVersion);
        return file;
    }

    private RemotePsiFile registerAccepted(SnapshotReader reader, String fileName) {
        RemotePsiFile file = psiManager.register(reader, fileName);
        RemotePsiFactory factory = file.getFactory();
        currentFactory = factory;
        currentSnapshotId = reader.snapshotId;
        generations.add(factory);
        return file;
    }

    // ---- 编辑路径（DocumentListener 调用，EDT 线程；本方法零阻塞） ----

    /**
     * Document 已修改：documentVersion++，CURRENT/其他态进入 DIRTY，
     * 并通过 ParseExecutor 异步发起全量重解析（进入 PARSING）。
     *
     * <p>合并策略：若已在 PARSING，仍发送新请求（携带更高版本）；
     * 旧请求的结果会因版本不匹配被丢弃。调用方（文本通道）负责按
     * {@link #latestParseVersion()} 决定是否合并节流。
     *
     * @return 发起解析使用的 documentVersion；无 ParseExecutor（只读模式）返回 -1
     */
    public long onDocumentEdited(String newText) {
        ParseExecutor exec = parseExecutor;
        lock.lock();
        try {
            long dv = documentVersion.incrementAndGet();
            if (exec == null) {
                state = State.DIRTY;
                return -1;
            }
            state = State.PARSING;
            pending = new PendingParse(dv);
            final long fDv = dv;
            final String text = newText;
            // 异步发起：不在当前线程（可能是 EDT）做任何 I/O。
            // ParseExecutor 实现必须自行保证异步执行。
            exec.requestParse(documentId, fDv, text);
            return dv;
        } finally {
            lock.unlock();
        }
    }

    /** 当前在途解析的 documentVersion；无在途解析返回 -1。 */
    public long latestParseVersion() {
        PendingParse p = pending;
        return p == null ? -1 : p.documentVersion;
    }

    // ---- 解析结果路径（后台线程回调） ----

    /**
     * Go Runtime 返回 Snapshot。只有携带 <b>当前</b> documentVersion 的结果
     * 才允许发布；过期（dv < 当前 或 不存在在途请求）结果一律丢弃。
     *
     * @return true = 已接受并完成切换（进入 CURRENT）；false = 过期丢弃
     */
    public boolean onSnapshotReady(long resultDocumentVersion, long snapshotId, Path snapshotPath)
            throws IOException {
        return onSnapshotReady(resultDocumentVersion, snapshotId,
                new RuntimeSupport.FileSnapshotSource(snapshotPath));
    }

    /** 解析结果路径（任意快照来源）：身份三重校验与过期丢弃规则同上。 */
    public boolean onSnapshotReady(long resultDocumentVersion, long snapshotId, SnapshotSource source)
            throws IOException {
        lock.lock();
        try {
            PendingParse p = pending;
            long curDv = documentVersion.get();
            boolean stale = p == null || resultDocumentVersion != curDv || resultDocumentVersion < curDv;
            if (stale) {
                staleParseDiscarded.incrementAndGet();
                discardedByDv.put(resultDocumentVersion, source.describe());
                // 若没有更新的在途请求，回到 DIRTY 等待下一次编辑触发
                if (p == null && state == State.PARSING) state = State.DIRTY;
                return false;
            }
            state = State.SWITCHING;
        } finally {
            lock.unlock();
        }

        // 映射 + 注册（I/O 在锁外）；shm transport 的 epoch 校验在 source.open() 内部
        SnapshotReader reader = source.open();
        // 严格校验：documentId 必须属于本会话；documentVersion 必须匹配；
        // snapshotId 必须与回调声明一致（防串包）。
        if (reader.documentId != documentId || reader.documentVersion != resultDocumentVersion
                || reader.snapshotId != snapshotId) {
            try { reader.close(); } catch (IOException ignored) {}
            lock.lock();
            try { state = State.DIRTY; } finally { lock.unlock(); }
            throw new IOException("snapshot identity mismatch: docId=" + reader.documentId
                    + " dv=" + reader.documentVersion + " snapId=" + Long.toUnsignedString(reader.snapshotId)
                    + " (expected " + documentId + "/" + resultDocumentVersion + "/"
                    + Long.toUnsignedString(snapshotId) + ")");
        }

        RemotePsiFactory oldFactory;
        lock.lock();
        try {
            // 双检：SWITCHING 期间如果又来了编辑（pending 更新），本次结果作废
            PendingParse p = pending;
            if (p != null && p.documentVersion != resultDocumentVersion) {
                staleParseDiscarded.incrementAndGet();
                discardedByDv.put(resultDocumentVersion, source.describe());
                try { reader.close(); } catch (IOException ignored) {}
                state = State.DIRTY;
                return false;
            }
            oldFactory = currentFactory;
            RemotePsiFactory factory = psiManager.register(reader, null).getFactory();
            currentFactory = factory;
            currentSnapshotId = reader.snapshotId;
            generations.add(factory);
            pending = null;
            psiGeneration.incrementAndGet();
            state = State.CURRENT;
        } finally {
            lock.unlock();
        }

        // 切换语义通道版本（过期结果防线）：在锁外执行
        notifySwitched(resultDocumentVersion, snapshotId);
        // 旧 generation：不再主动释放（旧 PSI 可能仍被引用）；
        // 由租约持有方在确认无引用后调用 releaseSnapshot 显式回收。
        if (oldFactory != null) {
            retainOldGeneration(oldFactory);
        }
        return true;
    }

    /** 语义通道切换钩子（覆盖以接入 TcpSemanticRpcClient.switchSnapshot 等）。 */
    protected void notifySwitched(long documentVersion, long snapshotId) {
        for (GenerationListener l : listeners) {
            l.onSwitched(documentId, documentVersion, snapshotId, psiGeneration.get());
        }
    }

    /** 旧 generation 保留钩子（覆盖以接入租约）。默认不做任何事。 */
    protected void retainOldGeneration(RemotePsiFactory oldFactory) { }

    public void addGenerationListener(GenerationListener l) { listeners.add(l); }

    // ---- 查询路径 ----

    /** 当前 generation 的 PsiFile。 */
    public RemotePsiFile currentFile() {
        RemotePsiFactory f = currentFactory;
        return f == null ? null : f.getFile();
    }

    /** 当前 generation 的工厂。 */
    public RemotePsiFactory currentFactory() { return currentFactory; }

    /** 语义结果是否过期（供 Semantic RPC 返回校验）。 */
    public boolean isSemanticStale(long snapshotId, long documentVersion) {
        RemotePsiFactory f = currentFactory;
        if (f == null) return true;
        if (f.getSnapshotId() != snapshotId) return true;
        return documentVersion < documentVersion();
    }

    /** 旧 generation 工厂列表（含当前），按切换顺序。 */
    public List<RemotePsiFactory> generations() { return List.copyOf(generations); }

    /**
     * 显式释放一个旧 generation 的 Snapshot（租约归还）。
     * 释放后依赖它的 PSI isValid() 变 false。当前 generation 不允许经此释放。
     *
     * @return true = 已释放
     */
    public boolean releaseGeneration(long snapshotId) throws IOException {
        lock.lock();
        try {
            if (snapshotId == currentSnapshotId) {
                throw new IllegalStateException("cannot release current generation " + snapshotId);
            }
        } finally {
            lock.unlock();
        }
        boolean removed = false;
        for (RemotePsiFactory f : generations) {
            if (f.getSnapshotId() == snapshotId) { generations.remove(f); removed = true; break; }
        }
        boolean released = psiManager.releaseSnapshot(snapshotId);
        if (lifecycle != null && (released || removed)) {
            lifecycle.release(snapshotId);
        }
        return released;
    }

    /** 丢弃记录（测试断言用）：dv -> 丢弃的快照路径。 */
    public Map<Long, String> discardedParses() { return Map.copyOf(discardedByDv); }
}
