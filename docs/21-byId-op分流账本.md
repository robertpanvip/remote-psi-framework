# byId op 本地/跨进程分流账本（2026-12-08）

> 目标：把 53 个 byId op 的归属逐条建账——哪些从 Go 侧 Snapshot 本地回答（零 IPC），
> 哪些必须跨进程问 Kotlin 真实 PSI。审计源：`PsiByIdService.kt`（408 行）+ `RealPsiByIdExecutor.kt`。

## 判定原则

一个 op 能本地回答，当且仅当**答案完全由一份不可变 Snapshot 决定**。Snapshot 已编码：
`NodeID / TypeID / Flags / parent·firstChild·nextSibling 紧凑下标 / UTF-16·byte range / name`。
凡依赖 `PsiReference` 解析结果、IDEA 环境状态（isPhysical/isWritable/导航覆盖）、
IDE 空白/注释过滤规则（code/visible leaf）的 op，Snapshot 无此信息，必须跨进程。

## 分流总览

| 归属 | 数量 | 路径 |
|---|---|---|
| 本地可答 | 37 | `LocalTreeView.localCall` → `LocalNode` 对象树指针（O(1) 或 O(descendants)/O(depth)） |
| 必须跨进程 | 15 | `ByIdClient.Call` → SPSC 环 → Kotlin executor |
| 传输层 | 1 | `OpBatch`，子命令逐条再分流 |

> Go 侧本地树已物化为 `*LocalNode` 对象树（见 docs/17 §14）：节点直接持有
> parent/children/sibling 指针，语言服务可零查表导航（纯指针 0.89ns）；byId 门面
> `Parent(id)` 等签名保留兼容，内部委托对象树。`LocalCapable` 分流判定不受影响。

## 37 个本地可答 op

| op | 方法 | 本地依据（Snapshot 字段/算法） |
|---|---|---|
| 1 | getParentById | `NodeRecord.ParentIndex` → O(1) |
| 2 | getChildrenById | 构造时推导的 `children[]` → O(1) 返回 |
| 3 | getFirstChildById | `FirstChildIndex` → O(1) |
| 4 | getLastChildById | 构造推导 `lastChild[]` → O(1) |
| 5 | getNextSiblingById | `NextSiblingIndex` → O(1) |
| 6 | getPrevSiblingById | 构造推导 `prevSibling[]` → O(1) |
| 7 | getContainingFileById | 单文件 Snapshot，任意节点 → `rootID` |
| 8 | findChildrenOfTypeById | 后代前序遍历 + `TypeID` 过滤 |
| 13 | getTextRangeById | `StartUTF16/EndUTF16` |
| 14 | getElementTypeIdById | `TypeID` |
| 15 | findElementByIdAtById | offset 相对元素起点，子树内 range 包含下钻 |
| 17 | getTextRangeInParentById | `start - parent.start` + textLength |
| 18 | getStartOffsetInParentById | `start - parent.start` |
| 19 | getTextLengthById | `end - start` |
| 20 | getTextOffsetById | `start` |
| 25 | isValidById | 原生树恒 true（id 在表内） |
| 28 | textContainsById | 按 byte range 扫 `sourceText` 的 rune |
| 33 | findChildOfTypeById | 后代遍历 + `TypeID`，取首个 |
| 34 | getChildrenOfTypeById | 后代遍历 + `TypeID` |
| 35 | findChildrenOfAnyTypeById | 后代遍历 + typeId 集合 |
| 36 | countChildrenOfTypeById | 后代遍历计数 |
| 37 | instanceOfById | 自身 `TypeID` 比较 |
| 38 | getParentOfTypeById | parent 链 + `TypeID`，strict 从父起 |
| 39 | getNonStrictParentOfTypeById | 同上 strict=false |
| 40 | getTopmostParentOfTypeById | parent 链最顶匹配者 |
| 41 | getContextOfTypeById | 原生树 context=parent，委托 38 |
| 42 | treeWalkUpById | parent 链全匹配者 |
| 43 | getDeepestFirstById | firstChild 链下钻 |
| 44 | getDeepestLastById | lastChild 链下钻 |
| 45 | isAncestorById | parent 链包含判定，strict 排除自身 |
| 46 | getDepthById | parent 链到祖先的深度，非祖先 -1 |
| 47 | findCommonContextById | 两节点 absDepth 对齐后同步上移求 LCA |
| 48 | findElementOfClassAtOffsetById | findElementAt + parent 链 `TypeID` |
| 49 | nextLeafById | 前序叶子序列后继 |
| 50 | prevLeafById | 前序叶子序列前驱 |
| 53 | collectElementsById | 后代前序遍历 |

## 15 个必须跨进程 op

| op | 方法 | 为何不能本地 |
|---|---|---|
| 9 | resolveById | `PsiReference.resolve()` 绑定只在 Kotlin 真实树 |
| 10 | getReferencesById | 全树 `PsiReference` 解析，Snapshot 无引用关系 |
| 11 | isReferenceToById | 依赖 9 的 resolve 结果 |
| 16 | findReferenceElementByIdAtById | `PsiTreeUtil.findReferenceAt` / 注入式引用 |
| 21 | getNavigationElementById | `PsiElement.getNavigationElement()` 语言可覆盖 |
| 22 | getOriginalElementById | `PsiElement.getOriginalElement()` IDEA 语义 |
| 24 | isEquivalentToById | `PsiElement.isEquivalentTo()` 结构等价语义 |
| 26 | isPhysicalById | 依赖 VirtualFile 环境（测试树 false/生产 true） |
| 27 | isWritableById | 依赖文件只读状态 |
| 29 | getReferenceElementById | 首个 `PsiReference` 的 owner |
| 30 | getRangeInElementById | `PsiReference.getRangeInElement()` |
| 31 | getAbsoluteRangeById | `PsiReference.getAbsoluteRange()` |
| 32 | isSoftById | `PsiReference.isSoft()` |
| 51 | nextCodeLeafById | IDE 空白/注释过滤规则（Snapshot 无 token 分类） |
| 52 | nextVisibleLeafById | IDE 可见性规则 |

## 语义对齐保障

1. **逐条出处**：每个本地 op 的算法注释标注对应的 `PsiByIdService.kt` 方法语义。
2. **端到端一致性**：`TestLocalShortcutMatchesCrossProcess` 对 39 个 case（覆盖全部 37 个
   可本地 op，含边界）比对本地短路 client 与纯跨进程 client 结果，全部一致。
3. **归属回归**：`TestSemanticOpsStillCrossProcess` 断言 15 个语义 op 未被误标为本地。
4. **换代一致性**：`TestLocalTreeGenerationInvalidation` 覆盖绑定/换代/解绑。

## 性能收益（端到端 `ByIdClient.Call`）

| 路径 | ns/op | allocs | 相对 |
|---|---|---|---|
| 本地短路 | 38.96 | 2 | 1× |
| 跨进程 | 1,864,388 | 12 | ≈47,850× |

跨进程只保留少数语义 op；语言服务（高亮/解析/跳转的纯结构部分）可在 Go/Rust 侧
本地完成，无需为每次 `getParentById` 付跨进程代价。
