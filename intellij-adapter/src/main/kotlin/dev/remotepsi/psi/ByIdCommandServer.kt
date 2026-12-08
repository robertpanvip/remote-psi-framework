// byId 命令服务端（Kotlin / IDEA 侧）：读反向 SPSC 环的纯整数请求，
// 查 PsiByIdService 执行 getXxxById，把结果 id[] 写回响应环。
//
// 架构（docs/17）：Kotlin 用 PsiBuilder 建原生 PSI 树（树的所有者与操作者），
// Go 通过 getXxxById 操作同一棵树。本类是这座桥的 Kotlin 端：
//
//   Go --[byIdReq 环: op+uint64]--> ByIdCommandServer --PsiByIdService--> Kotlin 原生 PSI 树
//   Go <--[byIdResp 环: status+uint64[]]-- ByIdCommandServer <--------------|
//
// 全程只有 uint64 id 过环；文本/坐标由 Go 本地 Snapshot 读取。
// PSI 执行通过 ByIdExecutor 接口注入，便于在 IDEA 读锁内安全调用、也便于单测注入假实现。
//
// 2026-12-09：由 Java 全量改写为 Kotlin（用户要求「不写 Java，全改 Kotlin，
// 发命令给 Kotlin 让他操作」）。resolveById/getReferencesById 仍留在 Kotlin 侧，
// 因为树由 Kotlin 维护、PsiReference.resolve 是原生能力——这是正确的归属。
package dev.remotepsi.psi

import java.io.IOException
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

class ByIdCommandServer private constructor(
    private val channel: FileChannel?,
    private val request: Ring?,   // Go 写 / Kotlin 读
    private val response: Ring?,  // Kotlin 写 / Go 读
    private val executor: ByIdExecutor
) : AutoCloseable {

    /** 操作码，与 Go semantic.ByIdOp 一一对应。 */
    object Op {
        const val GET_PARENT_BY_ID = 1
        const val GET_CHILDREN_BY_ID = 2
        const val GET_FIRST_CHILD_BY_ID = 3
        const val GET_LAST_CHILD_BY_ID = 4
        const val GET_NEXT_SIBLING_BY_ID = 5
        const val GET_PREV_SIBLING_BY_ID = 6
        const val GET_CONTAINING_FILE_BY_ID = 7
        const val FIND_CHILDREN_OF_TYPE_BY_ID = 8
        const val RESOLVE_BY_ID = 9
        const val GET_REFERENCES_BY_ID = 10
        const val IS_REFERENCE_TO_BY_ID = 11
        /** 批量命令：一次请求带多条子命令，摊薄跨进程往返。 */
        const val BATCH = 12
        /** getTextRangeById(id) -> [startUtf16, endUtf16]。 */
        const val GET_TEXT_RANGE_BY_ID = 13
        /** getElementTypeIdById(id) -> typeId（TYPE_<id> 数字部分）。 */
        const val GET_ELEMENT_TYPE_BY_ID = 14

        // ── 批次 1：标量导航（docs/20 §9）─────────────────────────────────
        const val FIND_ELEMENT_AT_BY_ID = 15            // (id, offsetUtf16) -> id
        const val FIND_REFERENCE_AT_BY_ID = 16          // (id, offsetUtf16) -> id
        const val GET_TEXT_RANGE_IN_PARENT_BY_ID = 17   // (id) -> [start,end]
        const val GET_START_OFFSET_IN_PARENT_BY_ID = 18 // (id) -> int
        const val GET_TEXT_LENGTH_BY_ID = 19            // (id) -> int
        const val GET_TEXT_OFFSET_BY_ID = 20            // (id) -> int

        // ── 批次 2：元素关系 ──────────────────────────────────────────────
        const val GET_NAVIGATION_ELEMENT_BY_ID = 21     // (id) -> id
        const val GET_ORIGINAL_ELEMENT_BY_ID = 22       // (id) -> id
        const val GET_CONTEXT_BY_ID = 23                // (id) -> id
        const val IS_EQUIVALENT_TO_BY_ID = 24           // (id, otherId) -> bool
        const val IS_VALID_BY_ID = 25                   // (id) -> bool
        const val IS_PHYSICAL_BY_ID = 26                // (id) -> bool
        const val IS_WRITABLE_BY_ID = 27                // (id) -> bool
        const val TEXT_CONTAINS_BY_ID = 28              // (id, charCode) -> bool

        // ── 批次 3：PsiReference 属性 ─────────────────────────────────────
        const val GET_REFERENCE_ELEMENT_BY_ID = 29      // (id) -> id
        const val GET_RANGE_IN_ELEMENT_BY_ID = 30       // (id) -> [start,end]
        const val GET_ABSOLUTE_RANGE_BY_ID = 31         // (id) -> [start,end]
        const val IS_SOFT_BY_ID = 32                    // (id) -> bool

        // ── 批次 4：PsiTreeUtil 核心 ──────────────────────────────────────
        const val FIND_CHILD_OF_TYPE_BY_ID = 33         // (id, typeId) -> id
        const val GET_CHILDREN_OF_TYPE_BY_ID = 34       // (id, typeId) -> id[]
        const val FIND_CHILDREN_OF_ANY_TYPE_BY_ID = 35  // (id, typeId...) -> id[]
        const val COUNT_CHILDREN_OF_TYPE_BY_ID = 36     // (id, typeId) -> int
        const val INSTANCE_OF_BY_ID = 37                // (id, typeId) -> bool
        const val GET_PARENT_OF_TYPE_BY_ID = 38         // (id, typeId, strict) -> id
        const val GET_NON_STRICT_PARENT_OF_TYPE_BY_ID = 39 // (id, typeId) -> id
        const val GET_TOPMOST_PARENT_OF_TYPE_BY_ID = 40 // (id, typeId) -> id
        const val GET_CONTEXT_OF_TYPE_BY_ID = 41        // (id, typeId, strict) -> id
        const val TREE_WALK_UP_BY_ID = 42               // (id, typeId) -> id[]
        const val GET_DEEPEST_FIRST_BY_ID = 43          // (id) -> id
        const val GET_DEEPEST_LAST_BY_ID = 44           // (id) -> id
        const val IS_ANCESTOR_BY_ID = 45                // (ancestorId, descendantId, strict) -> bool
        const val GET_DEPTH_BY_ID = 46                  // (ancestorId, descendantId) -> int
        const val FIND_COMMON_CONTEXT_BY_ID = 47        // (idA, idB) -> id
        const val FIND_ELEMENT_OF_CLASS_AT_OFFSET_BY_ID = 48 // (fileId, offset, typeId, strict) -> id

        // ── 批次 5：PsiTreeUtil 扩展 ──────────────────────────────────────
        const val NEXT_LEAF_BY_ID = 49                  // (id) -> id
        const val PREV_LEAF_BY_ID = 50                  // (id) -> id
        const val NEXT_CODE_LEAF_BY_ID = 51             // (id) -> id
        const val NEXT_VISIBLE_LEAF_BY_ID = 52          // (id) -> id
        const val COLLECT_ELEMENTS_BY_ID = 53           // (id) -> id[]
    }

    /** PSI 执行器：入参/返回全是 long id；由调用方在 IDEA 读锁内实现。 */
    interface ByIdExecutor {
        fun getParentById(id: Long): Long
        fun getChildrenById(id: Long): LongArray
        fun getFirstChildById(id: Long): Long
        fun getLastChildById(id: Long): Long
        fun getNextSiblingById(id: Long): Long
        fun getPrevSiblingById(id: Long): Long
        fun getContainingFileById(id: Long): Long
        fun resolveById(id: Long): Long
        fun getReferencesById(id: Long): LongArray

        /**
         * isReferenceToById(id, targetId)：id 是否为指向 targetId 的引用。
         * 基于 resolveById，但必须守卫 NULL_ID——否则无效 id（或非引用元素）
         * resolve 返回 -1 且 targetId=-1 时会误判 true。默认实现供旧 executor 兼容。
         */
        fun isReferenceToById(id: Long, targetId: Long): Boolean {
            if (id == ByIdCommandServer.NULL_ID || targetId == ByIdCommandServer.NULL_ID) return false
            val resolved = resolveById(id)
            return resolved != ByIdCommandServer.NULL_ID && resolved == targetId
        }

        /**
         * findChildrenOfTypeById(id, typeId)：硬切后按数字 typeId 过滤 elementType
         * ("TYPE_<id>")。默认实现返回空，保持旧 executor 源码兼容；真实实现见 RealPsiByIdExecutor。
         */
        fun findChildrenOfTypeIdById(id: Long, typeId: Long): LongArray = LongArray(0)

        /** getTextRangeById(id) -> [startUtf16, endUtf16]，纯整数标量。默认空。 */
        fun getTextRangeById(id: Long): IntArray = intArrayOf(-1, -1)

        /** getElementTypeById(id) -> 协议 typeId（TYPE_<id> 的数字部分）；非该格式 -1。默认 -1。 */
        fun getElementTypeIdById(id: Long): Long = -1L

        // ── 批次 1：标量导航（默认 -1 / 空，假表兼容）─────────────────────
        fun findElementByIdAtById(id: Long, offset: Int): Long = -1L
        fun findReferenceElementByIdAtById(id: Long, offset: Int): Long = -1L
        fun getTextRangeInParentById(id: Long): IntArray = intArrayOf(-1, -1)
        fun getStartOffsetInParentById(id: Long): Int = -1
        fun getTextLengthById(id: Long): Int = -1
        fun getTextOffsetById(id: Long): Int = -1

        // ── 批次 2：元素关系 ──────────────────────────────────────────────
        fun getNavigationElementById(id: Long): Long = -1L
        fun getOriginalElementById(id: Long): Long = -1L
        fun getContextById(id: Long): Long = -1L
        fun isEquivalentToById(id: Long, otherId: Long): Boolean = false
        fun isValidById(id: Long): Boolean = false
        fun isPhysicalById(id: Long): Boolean = false
        fun isWritableById(id: Long): Boolean = false
        fun textContainsById(id: Long, ch: Long): Boolean = false

        // ── 批次 3：PsiReference 属性 ─────────────────────────────────────
        fun getReferenceElementById(id: Long): Long = -1L
        fun getRangeInElementById(id: Long): IntArray = intArrayOf(-1, -1)
        fun getAbsoluteRangeById(id: Long): IntArray = intArrayOf(-1, -1)
        fun isSoftById(id: Long): Boolean = false

        // ── 批次 4：PsiTreeUtil 核心 ──────────────────────────────────────
        fun findChildOfTypeById(id: Long, typeId: Long): Long = -1L
        fun getChildrenOfTypeById(id: Long, typeId: Long): LongArray = LongArray(0)
        fun findChildrenOfAnyTypeById(id: Long, typeIds: LongArray): LongArray = LongArray(0)
        fun countChildrenOfTypeById(id: Long, typeId: Long): Int = 0
        fun instanceOfById(id: Long, typeId: Long): Boolean = false
        fun getParentOfTypeById(id: Long, typeId: Long, strict: Boolean): Long = -1L
        fun getNonStrictParentOfTypeById(id: Long, typeId: Long): Long = -1L
        fun getTopmostParentOfTypeById(id: Long, typeId: Long): Long = -1L
        fun getContextOfTypeById(id: Long, typeId: Long, strict: Boolean): Long = -1L
        fun treeWalkUpById(id: Long, typeId: Long): LongArray = LongArray(0)
        fun getDeepestFirstById(id: Long): Long = -1L
        fun getDeepestLastById(id: Long): Long = -1L
        fun isAncestorById(ancestorId: Long, descendantId: Long, strict: Boolean): Boolean = false
        fun getDepthById(ancestorId: Long, descendantId: Long): Int = -1
        fun findCommonContextById(aId: Long, bId: Long): Long = -1L
        fun findElementOfClassAtOffsetById(
            fileId: Long, offset: Int, typeId: Long, strict: Boolean
        ): Long = -1L

        // ── 批次 5：PsiTreeUtil 扩展 ──────────────────────────────────────
        fun nextLeafById(id: Long): Long = -1L
        fun prevLeafById(id: Long): Long = -1L
        fun nextCodeLeafById(id: Long): Long = -1L
        fun nextVisibleLeafById(id: Long): Long = -1L
        fun collectElementsById(id: Long): LongArray = LongArray(0)

        /**
         * 批量读锁外提：默认直接执行 body（假表/无 IDEA 环境不受影响）。
         * 接真实树的 executor 覆盖为「一次 runReadAction 包住整批」，其内部 read()
         * 检测到批量上下文后跳过内层锁——N 条子命令从 N 次读锁降到 1 次。
         */
        fun runBatch(body: () -> ByteArray): ByteArray = body()
    }

    companion object {
        const val NULL_ID: Long = -1L // 0xFFFF_FFFF_FFFF_FFFF

        // GlobalHeader 反向环偏移（与 Go arena.go 对齐）
        private const val OFF_BYID_REQ_OFFSET = 112
        private const val OFF_BYID_REQ_CAPACITY = 120
        private const val OFF_BYID_RESP_OFFSET = 128
        private const val OFF_BYID_RESP_CAPACITY = 136
        private const val FRAME_HEADER = 16
        private const val MAGIC = 0x3153_5249_5350_5249L

        private val LONG_VIEW: VarHandle = MethodHandles.byteBufferViewVarHandle(
            LongArray::class.java, ByteOrder.LITTLE_ENDIAN
        )

        /** 打开 arena 的反向 byId 环。未启用（偏移为 0）时抛 IOException。 */
        @JvmStatic
        @Throws(IOException::class)
        fun open(arenaPath: Path, executor: ByIdExecutor): ByIdCommandServer {
            val ch = FileChannel.open(arenaPath, StandardOpenOption.READ, StandardOpenOption.WRITE)
            try {
                val g = ch.map(FileChannel.MapMode.READ_ONLY, 0, 256).order(ByteOrder.LITTLE_ENDIAN)
                if ((LONG_VIEW.get(g, 0) as Long) != MAGIC) throw IOException("bad arena magic")
                val reqOff = LONG_VIEW.get(g, OFF_BYID_REQ_OFFSET) as Long
                val reqCap = LONG_VIEW.get(g, OFF_BYID_REQ_CAPACITY) as Long
                val respOff = LONG_VIEW.get(g, OFF_BYID_RESP_OFFSET) as Long
                val respCap = LONG_VIEW.get(g, OFF_BYID_RESP_CAPACITY) as Long
                if (reqOff <= 0 || respOff <= 0 || reqCap < FRAME_HEADER + 8 || respCap != reqCap) {
                    throw IOException(
                        "byId rings not enabled in arena $arenaPath (reqOff=$reqOff respOff=$respOff)"
                    )
                }
                return ByIdCommandServer(ch, mapRing(ch, reqOff, reqCap), mapRing(ch, respOff, respCap), executor)
            } catch (t: Throwable) {
                ch.close()
                throw t
            }
        }

        @Throws(IOException::class)
        private fun mapRing(ch: FileChannel, off: Long, cap: Long): Ring {
            val bb = ch.map(FileChannel.MapMode.READ_WRITE, off, FRAME_HEADER + cap)
                .order(ByteOrder.LITTLE_ENDIAN)
            return Ring(bb, cap)
        }

        /** 仅进程内测试用：不打开 arena，直接构造一个只含 executor 的分发器。 */
        @JvmStatic
        fun forDispatch(executor: ByIdExecutor): ByIdCommandServer =
            ByIdCommandServer(null, null, null, executor)

        /** 响应帧的 status：0=成功。 */
        @JvmStatic
        fun responseStatus(resp: ByteArray): Int =
            ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN).getInt(0)

        /** 解码响应帧：[u32 status][u32 count][u64 ids...]，供测试对拍。 */
        @JvmStatic
        fun decodeStatus(resp: ByteArray): LongArray {
            val b = ByteBuffer.wrap(resp).order(ByteOrder.LITTLE_ENDIAN)
            val count = b.getInt(4)
            val ids = LongArray(count)
            for (i in 0 until count) ids[i] = b.getLong(8 + i * 8)
            return ids
        }

        /** 编码一条错误响应帧：[u32 status=1][u32 count=0]（未绑定文档等错误路径）。 */
        @JvmStatic
        fun encodeError(): ByteArray = encode(1, LongArray(0))

        /** 编码请求帧：[u32 op][u32 argc][u64 args...]，供测试构造。 */
        @JvmStatic
        fun encodeRequest(op: Int, vararg args: Long): ByteArray {
            val b = ByteBuffer.allocate(8 + 8 * args.size).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(0, op)
            b.putInt(4, args.size)
            for (i in args.indices) b.putLong(8 + i * 8, args[i])
            return b.array()
        }

        private fun one(id: Long): LongArray = longArrayOf(id)

        /** bool -> 单 u64 槽（1/0），统一 bool 类 op 的编码。 */
        private fun bool(value: Boolean): Long = if (value) 1L else 0L

        /** 响应帧：[u32 status][u32 count][u64 id]... */
        private fun encode(status: Int, ids: LongArray): ByteArray {
            val b = ByteBuffer.allocate(8 + 8 * ids.size).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(0, status)
            b.putInt(4, ids.size)
            for (i in ids.indices) b.putLong(8 + i * 8, ids[i])
            return b.array()
        }
    }

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    /** 处理一条环上请求：解码纯整数帧 → dispatch → 写回响应环。 */
    private fun handleOne(requestId: Long, payload: ByteArray) {
        response!!.tryWrite(requestId, dispatch(payload))
    }

    /**
     * 纯整数帧分发：请求 payload → 响应 payload。环路径 handleOne 与进程内测试
     * 共用这一段逻辑，保证「真实 executor 测试」与「Go 跨进程命令」走完全相同的 op 分派。
     * 请求帧：[u32 op][u32 argc][u64 args...]；响应帧：[u32 status][u32 count][u64 ids...]。
     */
    fun dispatch(payload: ByteArray): ByteArray {
        if (payload.size < 8) return encode(1, LongArray(0))
        val f = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val op = f.getInt(0)
        if (op == Op.BATCH) return dispatchBatch(payload)
        val argc = f.getInt(4)
        if (argc < 0 || payload.size < 8 + 8 * argc) return encode(1, LongArray(0))
        val args = LongArray(argc)
        for (i in 0 until argc) args[i] = f.getLong(8 + i * 8)

        val out: LongArray =
            try {
                when (op) {
                    Op.GET_PARENT_BY_ID -> one(executor.getParentById(args[0]))
                    Op.GET_CHILDREN_BY_ID -> executor.getChildrenById(args[0])
                    Op.GET_FIRST_CHILD_BY_ID -> one(executor.getFirstChildById(args[0]))
                    Op.GET_LAST_CHILD_BY_ID -> one(executor.getLastChildById(args[0]))
                    Op.GET_NEXT_SIBLING_BY_ID -> one(executor.getNextSiblingById(args[0]))
                    Op.GET_PREV_SIBLING_BY_ID -> one(executor.getPrevSiblingById(args[0]))
                    Op.GET_CONTAINING_FILE_BY_ID -> one(executor.getContainingFileById(args[0]))
                    Op.FIND_CHILDREN_OF_TYPE_BY_ID -> executor.findChildrenOfTypeIdById(args[0], args[1])
                    Op.RESOLVE_BY_ID -> one(executor.resolveById(args[0]))
                    Op.GET_REFERENCES_BY_ID -> executor.getReferencesById(args[0])
                    Op.IS_REFERENCE_TO_BY_ID -> one(if (executor.isReferenceToById(args[0], args[1])) 1L else 0L)
                    Op.GET_TEXT_RANGE_BY_ID -> {
                        val r = executor.getTextRangeById(args[0])
                        longArrayOf(r[0].toLong(), r[1].toLong())
                    }
                    Op.GET_ELEMENT_TYPE_BY_ID -> one(executor.getElementTypeIdById(args[0]))

                    // ── 批次 1：标量导航 ──────────────────────────────────
                    Op.FIND_ELEMENT_AT_BY_ID -> one(executor.findElementByIdAtById(args[0], args[1].toInt()))
                    Op.FIND_REFERENCE_AT_BY_ID -> one(executor.findReferenceElementByIdAtById(args[0], args[1].toInt()))
                    Op.GET_TEXT_RANGE_IN_PARENT_BY_ID -> {
                        val r = executor.getTextRangeInParentById(args[0]); longArrayOf(r[0].toLong(), r[1].toLong())
                    }
                    Op.GET_START_OFFSET_IN_PARENT_BY_ID -> one(executor.getStartOffsetInParentById(args[0]).toLong())
                    Op.GET_TEXT_LENGTH_BY_ID -> one(executor.getTextLengthById(args[0]).toLong())
                    Op.GET_TEXT_OFFSET_BY_ID -> one(executor.getTextOffsetById(args[0]).toLong())

                    // ── 批次 2：元素关系 ──────────────────────────────────
                    Op.GET_NAVIGATION_ELEMENT_BY_ID -> one(executor.getNavigationElementById(args[0]))
                    Op.GET_ORIGINAL_ELEMENT_BY_ID -> one(executor.getOriginalElementById(args[0]))
                    Op.GET_CONTEXT_BY_ID -> one(executor.getContextById(args[0]))
                    Op.IS_EQUIVALENT_TO_BY_ID -> one(bool(executor.isEquivalentToById(args[0], args[1])))
                    Op.IS_VALID_BY_ID -> one(bool(executor.isValidById(args[0])))
                    Op.IS_PHYSICAL_BY_ID -> one(bool(executor.isPhysicalById(args[0])))
                    Op.IS_WRITABLE_BY_ID -> one(bool(executor.isWritableById(args[0])))
                    Op.TEXT_CONTAINS_BY_ID -> one(bool(executor.textContainsById(args[0], args[1])))

                    // ── 批次 3：PsiReference 属性 ─────────────────────────
                    Op.GET_REFERENCE_ELEMENT_BY_ID -> one(executor.getReferenceElementById(args[0]))
                    Op.GET_RANGE_IN_ELEMENT_BY_ID -> {
                        val r = executor.getRangeInElementById(args[0]); longArrayOf(r[0].toLong(), r[1].toLong())
                    }
                    Op.GET_ABSOLUTE_RANGE_BY_ID -> {
                        val r = executor.getAbsoluteRangeById(args[0]); longArrayOf(r[0].toLong(), r[1].toLong())
                    }
                    Op.IS_SOFT_BY_ID -> one(bool(executor.isSoftById(args[0])))

                    // ── 批次 4：PsiTreeUtil 核心 ──────────────────────────
                    Op.FIND_CHILD_OF_TYPE_BY_ID -> one(executor.findChildOfTypeById(args[0], args[1]))
                    Op.GET_CHILDREN_OF_TYPE_BY_ID -> executor.getChildrenOfTypeById(args[0], args[1])
                    Op.FIND_CHILDREN_OF_ANY_TYPE_BY_ID -> executor.findChildrenOfAnyTypeById(args[0], args.copyOfRange(1, args.size))
                    Op.COUNT_CHILDREN_OF_TYPE_BY_ID -> one(executor.countChildrenOfTypeById(args[0], args[1]).toLong())
                    Op.INSTANCE_OF_BY_ID -> one(bool(executor.instanceOfById(args[0], args[1])))
                    Op.GET_PARENT_OF_TYPE_BY_ID -> one(executor.getParentOfTypeById(args[0], args[1], args[2] != 0L))
                    Op.GET_NON_STRICT_PARENT_OF_TYPE_BY_ID -> one(executor.getNonStrictParentOfTypeById(args[0], args[1]))
                    Op.GET_TOPMOST_PARENT_OF_TYPE_BY_ID -> one(executor.getTopmostParentOfTypeById(args[0], args[1]))
                    Op.GET_CONTEXT_OF_TYPE_BY_ID -> one(executor.getContextOfTypeById(args[0], args[1], args[2] != 0L))
                    Op.TREE_WALK_UP_BY_ID -> executor.treeWalkUpById(args[0], args[1])
                    Op.GET_DEEPEST_FIRST_BY_ID -> one(executor.getDeepestFirstById(args[0]))
                    Op.GET_DEEPEST_LAST_BY_ID -> one(executor.getDeepestLastById(args[0]))
                    Op.IS_ANCESTOR_BY_ID -> one(bool(executor.isAncestorById(args[0], args[1], args[2] != 0L)))
                    Op.GET_DEPTH_BY_ID -> one(executor.getDepthById(args[0], args[1]).toLong())
                    Op.FIND_COMMON_CONTEXT_BY_ID -> one(executor.findCommonContextById(args[0], args[1]))
                    Op.FIND_ELEMENT_OF_CLASS_AT_OFFSET_BY_ID ->
                        one(executor.findElementOfClassAtOffsetById(args[0], args[1].toInt(), args[2], args[3] != 0L))

                    // ── 批次 5：PsiTreeUtil 扩展 ──────────────────────────
                    Op.NEXT_LEAF_BY_ID -> one(executor.nextLeafById(args[0]))
                    Op.PREV_LEAF_BY_ID -> one(executor.prevLeafById(args[0]))
                    Op.NEXT_CODE_LEAF_BY_ID -> one(executor.nextCodeLeafById(args[0]))
                    Op.NEXT_VISIBLE_LEAF_BY_ID -> one(executor.nextVisibleLeafById(args[0]))
                    Op.COLLECT_ELEMENTS_BY_ID -> executor.collectElementsById(args[0])

                    else -> return encode(1, LongArray(0))
                }
            } catch (t: Throwable) {
                return encode(1, LongArray(0))
            }
        return encode(0, out)
    }

    /**
     * 批量命令分发：与 Go EncodeByIdBatch/DecodeByIdBatch 帧格式一致。
     * 请求：[u32 op=BATCH][u32 argc=0][u32 subCount][每子: u32 len][u32 pad][bytes]
     * 响应：[u32 status=0][u32 subCount][每子: u32 len][u32 pad][bytes]
     * 每条子帧递归走 [dispatch]，保证与单命令完全相同的 op 分派逻辑。
     */
    private fun dispatchBatch(payload: ByteArray): ByteArray {
        if (payload.size < 16) return encode(1, LongArray(0))
        val f = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val subCount = f.getInt(8)
        if (subCount < 0) return encode(1, LongArray(0))

        // 读锁外提：整批只加一次 IDEA 读锁（executor 覆盖 enterBatch 时生效），
        // 子命令在批量上下文内跳过各自的 runReadAction，消除 N 次读锁与嵌套读锁。
        fun runBatch(): ByteArray {
            var off = 16
            val subResponses = ArrayList<ByteArray>(subCount)
            for (i in 0 until subCount) {
                if (off + 8 > payload.size) return encode(1, LongArray(0))
                val len = f.getInt(off)
                val pad = f.getInt(off + 4)
                off += 8
                if (len < 0 || off + len + pad > payload.size) return encode(1, LongArray(0))
                val sub = ByteArray(len)
                System.arraycopy(payload, off, sub, 0, len)
                off += len + pad
                subResponses.add(dispatch(sub)) // 递归：子帧走完全相同的分派
            }
            // 打包响应：[u32 status=0][u32 subCount][每子: u32 len][u32 pad][bytes]
            var size = 8
            for (r in subResponses) size += 8 + r.size + ((8 - r.size % 8) % 8)
            val out = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            out.putInt(0, 0)
            out.putInt(4, subResponses.size)
            var o = 8
            for (r in subResponses) {
                val pad = (8 - r.size % 8) % 8
                out.putInt(o, r.size)
                out.putInt(o + 4, pad)
                o += 8
                System.arraycopy(r, 0, out.array(), o, r.size)
                o += r.size + pad
            }
            return out.array()
        }

        return executor.runBatch { runBatch() }
    }

    /** 启动后台轮询线程。 */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        val req = request ?: return
        val resp = response ?: return
        worker = Thread({
            val scratch = Scratch()
            while (running.get()) {
                val requestId = req.tryReadInto(scratch)
                if (requestId != 0L) {
                    handleOne(requestId, scratch.consume())
                    continue
                }
                Thread.yield()
            }
        }, "byid-command-server").apply {
            isDaemon = true
            start()
        }
    }

    /** 单步处理（测试/手动驱动用，不启线程）。返回是否读到一帧。 */
    fun pollOnce(): Boolean {
        val scratch = Scratch()
        val requestId = request!!.tryReadInto(scratch)
        if (requestId == 0L) return false
        handleOne(requestId, scratch.consume())
        return true
    }

    override fun close() {
        running.set(false)
        worker?.let {
            try {
                it.join(1000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        channel?.close()
    }

    private class Scratch {
        var buf: ByteArray = ByteArray(128)
        fun consume(): ByteArray {
            val out = buf
            buf = ByteArray(128)
            return out
        }
    }

    // ---- SPSC Ring 视图（与 Go commandring.go 布局一致）----
    private class Ring(val bb: ByteBuffer, val cap: Long) {
        fun head(): Long = LONG_VIEW.getAcquire(bb, 0) as Long
        fun setHead(v: Long) { LONG_VIEW.setRelease(bb, 0, v) }
        fun tail(): Long = LONG_VIEW.getAcquire(bb, 8) as Long
        fun setTail(v: Long) { LONG_VIEW.setRelease(bb, 8, v) }

        fun tryWrite(requestId: Long, payload: ByteArray): Boolean {
            val total = FRAME_HEADER + payload.size
            if (total > cap) return false
            val h = head()
            val t = tail()
            if (total > cap - (h - t)) return false
            val frame = ByteArray(total)
            val f = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN)
            f.putInt(0, payload.size)
            f.putInt(4, 0)
            f.putLong(8, requestId)
            System.arraycopy(payload, 0, frame, FRAME_HEADER, payload.size)
            writeBytes(h, frame)
            setHead(h + total)
            return true
        }

        fun tryReadInto(s: Scratch): Long {
            val t = tail()
            val h = head()
            val avail = h - t
            if (avail < FRAME_HEADER) return 0L
            val header = readBytes(t, FRAME_HEADER)
            val f = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val plen = f.getInt(0)
            val total = FRAME_HEADER + plen.toLong()
            if (total > cap || avail < total) return 0L
            val frame = readBytes(t, total.toInt())
            val requestId = ByteBuffer.wrap(frame, 8, 8).order(ByteOrder.LITTLE_ENDIAN).getLong()
            s.buf = Arrays.copyOfRange(frame, FRAME_HEADER, frame.size)
            setTail(t + total)
            return requestId
        }

        private fun writeBytes(pos: Long, b: ByteArray) {
            val start = (pos and (cap - 1)).toInt()
            val first = Math.min(b.size, cap.toInt() - start)
            for (i in 0 until first) bb.put(FRAME_HEADER + start + i, b[i])
            for (i in first until b.size) bb.put(FRAME_HEADER + i - first, b[i])
        }

        private fun readBytes(pos: Long, len: Int): ByteArray {
            val start = (pos and (cap - 1)).toInt()
            val first = Math.min(len, cap.toInt() - start)
            val out = ByteArray(len)
            for (i in 0 until first) out[i] = bb.get(FRAME_HEADER + start + i)
            for (i in first until len) out[i] = bb.get(FRAME_HEADER + i - first)
            return out
        }
    }
}
