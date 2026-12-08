# 20. PSI API 覆盖矩阵 —— byId 门面 vs 原生 PSI（账本）

> 分支：`research/pk-builder-native-ast`
> 建立日期：2026-12-11
> 方法来源：IDEA 2026.2 SDK（`intellij.platform.core.jar`）用 `javap` 实测签名，非凭印象。
> 计数口径：**去重方法名**（`javap | grep '^  public' | 提取方法名 | sort -u`），
> 排除 static 字段与桥接签名的重复行。例：`PsiElement` 的 `javap` 有 56 行 public，
> 去重后 **53 个方法名**。
> 目的：把"和 PSI 对齐到什么程度"从口头说法变成**逐方法可核对的账本**，并据此分批补齐。

## 1. 结论摘要（一句话）

**基本 API 已对齐，全部 API 远未对齐。** 核心导航/语义约 14 个方法已进 byId 协议；
`PsiElement` 单个接口去重后就有 **53 个方法名**（我们覆盖 10 个，**约 19%**）。
但"PSI 所有 API 全对齐"是伪目标——需按架构边界分类，只对齐"通用只读 + 可纯整数表达"那一层。

## 2. 分类口径（四类）

| 类别 | 含义 | 处理 |
|---|---|---|
| ✅ **已对齐** | 已进 byId 协议（op 1–14）或有等价 byId 实现 | 保持，补测试 |
| 🔵 **可对齐** | 只读、返回 PSI 元素或标量，可纯整数表达 | **逐批补进协议** |
| 🟡 **架构外** | 返回字符串/对象/上下文，Go 本地 Snapshot 或 IDEA 侧已有 | 不进环，文档标注归属 |
| 🔴 **不该对齐** | 写操作（add/delete/replace/setName）或语言特定子类 | 走 RPC / 重新解析，不进 byId |

分类原则：
- **纯整数可表达** = 参数是 id/offset/长度，返回值是 id/scalar/bool —— 才能进 SPSC 环。
- **字符串不进环**（用户锁定）：`getText`/`getName`/`getCanonicalText` 等 Go 从 Snapshot 读。
- **写操作不进 byId**：只读树，修改走 rename RPC / 重新解析换代。
- **语言特定子类**（PsiClass/PsiMethod/PsiField 等 Java 插件类）：我们的 Simple/TOML 语言无这些方法，对齐无意义。

## 3. PsiElement（56 方法）逐项分类

| PSI 方法 | 类别 | byId 现状 / 归属 |
|---|---|---|
| `getParent()` | ✅ 已对齐 | `getParentById` op1，O(1) |
| `getChildren()` | ✅ 已对齐 | `getChildrenById` op2 |
| `getFirstChild()` | ✅ 已对齐 | `getFirstChildById` op3 |
| `getLastChild()` | ✅ 已对齐 | `getLastChildById` op4 |
| `getNextSibling()` | ✅ 已对齐 | `getNextSiblingById` op5 |
| `getPrevSibling()` | ✅ 已对齐 | `getPrevSiblingById` op6 |
| `getContainingFile()` | ✅ 已对齐 | `getContainingFileById` op7 |
| `getTextRange()` | ✅ 已对齐 | `getTextRangeById` op13（两 u64 槽） |
| `getNode()` | 🟡 架构外 | 返回 ASTNode 对象，Kotlin 内部使用；Go 不需 |
| `getReference()` / `getReferences()` | ✅ 已对齐 | `resolveById` op9 / `getReferencesById` op10 |
| `findElementAt(int offset)` | 🔵 可对齐 | 缺：`findElementByIdAt(id, offset)` → id |
| `findReferenceAt(int offset)` | 🔵 可对齐 | 缺：`findReferenceByIdAt(id, offset)` → id |
| `getTextRangeInParent()` | 🔵 可对齐 | 缺：返回 [start,end]，同 op13 编码 |
| `getStartOffsetInParent()` | 🔵 可对齐 | 缺：标量 int → u64 |
| `getTextLength()` | 🔵 可对齐 | 缺：标量 int |
| `getTextOffset()` | 🔵 可对齐 | 缺：标量 int |
| `getNavigationElement()` | 🔵 可对齐 | 缺：返回 PsiElement → id |
| `getOriginalElement()` | 🔵 可对齐 | 缺：返回 PsiElement → id |
| `getContext()` | 🔵 可对齐 | 缺：返回 PsiElement → id |
| `isEquivalentTo(PsiElement)` | 🔵 可对齐 | 缺：`isEquivalentToById(id, otherId)` → bool |
| `isValid()` | 🔵 可对齐 | 缺：标量 bool |
| `isPhysical()` | 🔵 可对齐 | 缺：标量 bool（原生树恒 true，需实测） |
| `isWritable()` | 🔵 可对齐 | 缺：标量 bool（只读树恒 false，需实测） |
| `textContains(char)` | 🔵 可对齐 | 缺：char → u64，bool |
| `textMatches(CharSequence/PsiElement)` | 🟡 架构外 | 字符串入参，Go 本地 Snapshot 比较 |
| `getLanguage()` | 🟡 架构外 | 返回 Language 对象；Go 已知语言 |
| `getProject()` / `getManager()` | 🟡 架构外 | IDEA 宿主对象，不跨进程 |
| `getResolveScope()` / `getUseScope()` | 🟡 架构外 | SearchScope 对象，语义层处理 |
| `getText()` / `textToCharArray()` | 🟡 架构外 | 字符串，Go 本地 Snapshot 读 |
| `accept(visitor)` / `acceptChildren(visitor)` | 🟡 架构外 | visitor 是宿主回调，Kotlin 内部用 |
| `getCopyableUserData(Key)` / `putCopyableUserData` | 🟡 架构外 | Key 对象 + 类型化数据，不跨进程 |
| `getOwnDeclarations()` / `getOwnReferences()` | 🟡 架构外 | 模型对象集合，语义层处理 |
| `processDeclarations(...)` | 🟡 架构外 | Processor 回调 + ResolveState 对象 |
| `copy()` | 🟡 架构外 | 返回可修改副本，只读树不支持 |
| `toString()` | 🟡 架构外 | 调试用 |
| `add` / `addBefore` / `addAfter` / `addRange*` / `checkAdd` | 🔴 不该对齐 | 写操作，只读树拒绝 |
| `delete` / `checkDelete` / `deleteChildRange` / `replace` | 🔴 不该对齐 | 写操作，走换代/RPC |

小计（按方法名，去重 53）：✅ 10 · 🔵 14 · 🟡 18 · 🔴 9 ≈ 51（余 2 为重载签名 `textMatches`/桥接，归类已覆盖）

## 4. PsiFile（17 方法）—— 基本不进 byId

| PSI 方法 | 类别 | 归属 |
|---|---|---|
| `getOriginalFile()` / `getPsiRoots()` | 🔵 可对齐 | 低优先级，文件级导航 |
| `getVirtualFile()` / `getContainingDirectory()` / `getParent()` | 🟡 架构外 | VFS/目录对象，IDEA 侧 |
| `getModificationStamp()` | 🔵 可对齐 | 标量 long，换代判定有用 |
| `getFileType()` / `getViewProvider()` / `getFileDocument()` / `getNode()` / `getFileElementType()` | 🟡 架构外 | 宿主对象 |
| `subtreeChanged()` / `clearCaches()` | 🔴 不该对齐 | 变更通知，换代机制处理 |

## 5. PsiNamedElement（3 方法）

| PSI 方法 | 类别 | 归属 |
|---|---|---|
| `getName()` | 🟡 架构外 | 字符串，Go 从 Snapshot `nameOffset/nameLength` 读 |
| `setName(String)` | 🔴 不该对齐 | 写操作，走 rename RPC |

## 6. PsiReference（12 方法）

| PSI 方法 | 类别 | byId 现状 / 归属 |
|---|---|---|
| `resolve()` | ✅ 已对齐 | `resolveById` op9 |
| `isReferenceTo(PsiElement)` | ✅ 已对齐 | `isReferenceToById` op11（已修 NULL_ID bug） |
| `getElement()` | 🔵 可对齐 | 引用 → owner 元素 id |
| `getRangeInElement()` / `getAbsoluteRange()` | 🔵 可对齐 | 返回 [start,end]，同 op13 |
| `isSoft()` | 🔵 可对齐 | 标量 bool |
| `getCanonicalText()` | 🟡 架构外 | 字符串，语义层 |
| `getVariants()` | 🟡 架构外 | completion 走 `SemanticRpcClient` |
| `handleElementRename(String)` / `bindToElement(PsiElement)` | 🔴 不该对齐 | 写操作，走 rename RPC |

## 7. PsiTreeUtil（71 静态方法）—— 挑常用只读类

| PSI 工具方法 | 类别 | byId 现状 / 归属 |
|---|---|---|
| `findChildrenOfType` | ✅ 已对齐 | `findChildrenOfTypeById` op8 |
| `findChildOfType` / `getChildOfType` / `getChildrenOfType` | 🔵 可对齐 | 按 typeId 过滤，复用 op8 机制 |
| `getParentOfType` / `getNonStrictParentOfType` / `getTopmostParentOfType` | 🔵 可对齐 | 沿 parent 链按 typeId 查 |
| `getContextOfType` / `findFirstContext` / `findCommonContext` | 🔵 可对齐 | context 链查询 |
| `treeWalkUp` | 🔵 可对齐 | Processor 回调改 id 列表 |
| `getDeepestFirst` / `getDeepestLast` | 🔵 可对齐 | 返回 id |
| `isAncestor` / `instanceOf` | 🔵 可对齐 | bool，按 typeId |
| `findElementOfClassAtOffset` | 🔵 可对齐 | offset + typeId → id |
| `nextLeaf` / `prevLeaf` / `nextCodeLeaf` / `nextVisibleLeaf` | 🔵 可对齐 | 基于 children/sibling 链 |
| `countChildrenOfType` / `getDepth` | 🔵 可对齐 | 标量 int |
| `collectElements` / `collectElementsOfType` / `findChildrenOfAnyType` | 🔵 可对齐 | 返回 id[] |
| `getStubChildOfType` / `getStubChildrenOfTypeAsList` | 🟡 架构外 | stub 树，本方案无 stub |
| `getInjectedElements` / `findSameElementInCopy` / `mark` / `releaseMark` | 🟡 架构外 | 宿主/变更机制 |

## 8. 汇总统计

| 接口 | 去重方法名 | ✅ 已对齐 | 🔵 可对齐 | 🟡 架构外 | 🔴 不该对齐 |
|---|---|---|---|---|---|
| PsiElement | 53 | 10 | 14 | ~18 | ~9 |
| PsiFile | 13 | 0 | 3 | 8 | 2 |
| PsiNamedElement | 2 | 0 | 0 | 1 | 1 |
| PsiReference | 10 | 2 | 4 | 2 | 2 |
| PsiTreeUtil | 67 | 1 | ~30 | ~8 | 0 |
| **合计** | **145** | **13** | **~51** | **~37** | **~14** |

> 计数口径：`javap` 输出提取方法名去重。重载签名（如 `textMatches` 两参/`addRange*` 通配）
> 按一行归类，故分类小计与去重总数有 ±2 容差，不影响结论。PsiTreeUtil 的可对齐数为
> 按"只读 + 可纯整数表达"估算，实施时逐个复核。

**结论**：真正值得补的是 🔵 **可对齐约 51 个**（其中 PsiTreeUtil ~30 优先级低于 PsiElement/PsiReference ~20）。
其余 🟡 架构外（字符串/对象，已有归属）与 🔴 不该对齐（写操作）**不是缺陷**，是设计边界。

## 9. 逐批实施计划

每批：Kotlin gateway 方法 → op 常量 → dispatch → Go 协议/客户端 → 单测对拍 → 文档勾选 → 提交推送。

- **批次 1：标量导航**（PsiElement 6 个）
  `findElementByIdAt` / `findReferenceByIdAt` / `getTextRangeInParentById` /
  `getStartOffsetInParentById` / `getTextLengthById` / `getTextOffsetById`
- **批次 2：元素关系**（PsiElement 5 个）
  `getNavigationElementById` / `getOriginalElementById` / `getContextById` /
  `isEquivalentToById` / `isValidById`（+ isPhysical/isWritable/textContains）
- **批次 3：PsiReference 补齐**（4 个）
  `getElementById` / `getRangeInElementById` / `getAbsoluteRangeById` / `isSoftById`
- **批次 4：PsiTreeUtil 核心**（~10 个）
  `findChildOfTypeById` / `getParentOfTypeById` / `getDeepestFirstById` /
  `isAncestorById` / `getChildrenOfTypeById` 等
- **批次 5：PsiTreeUtil 扩展**（剩余 ~15 个）
  context 链、leaf 导航、collect 系列

**守住的边界**（不因补方法而破坏）：
1. 字符串永不进环（getText/getName/getCanonicalText 走 Snapshot）
2. 写操作永不进 byId（走 RPC/换代）
3. id 统一为 Snapshot NodeID（nodeId↔index O(1) 转换不变）
4. 测试文件只增不改（工程纪律）

## 10. 与"索引"问题的关系

`getReferencesById`（op10）当前是全树 O(n) 扫描，是 🔵 可对齐方法里唯一的性能短板。
两个加速方向（已在对话讨论，未实施）：
- **方案 A**：Kotlin 侧建引用倒排表（建树时一次遍历缓存 target→refs），查询 O(命中)，守住"语义在 Kotlin"。
- **方案 B**：复用已有 Go `ProjectIndex` 投影索引（`docs/10 §6.8`），偏离原归属但收益最大。

建议 A 为主、B 为可选加速层。此问题独立于"补齐方法集"，可并行推进。

## 11. 批次 1–5 实施完成（2026-12-11）

5 批已全部落地，byId 协议从 14 个 op 扩到 **53 个 op**。三层全打通：
`Op 常量` → `ByIdExecutor 接口默认方法（假表兼容）` → `dispatch when` →
`RealPsiByIdExecutor（nodeId↔index 转换）` → `PsiByIdService（index 空间实现）` →
Go `ByIdOp 常量 + ByIdClient 便捷方法`。纯整数边界不变。

| 批次 | op | 方法（byId） |
|---|---|---|
| 1 标量导航 | 15–20 | `findElementByIdAtById` / `findReferenceElementByIdAtById` / `getTextRangeInParentById` / `getStartOffsetInParentById` / `getTextLengthById` / `getTextOffsetById` |
| 2 元素关系 | 21–28 | `getNavigationElementById` / `getOriginalElementById` / `getContextById` / `isEquivalentToById` / `isValidById` / `isPhysicalById` / `isWritableById` / `textContainsById` |
| 3 PsiReference | 29–32 | `getReferenceElementById` / `getRangeInElementById` / `getAbsoluteRangeById` / `isSoftById` |
| 4 PsiTreeUtil 核心 | 33–48 | `findChildOfTypeById` / `getChildrenOfTypeById` / `findChildrenOfAnyTypeById` / `countChildrenOfTypeById` / `instanceOfById` / `getParentOfTypeById` / `getNonStrictParentOfTypeById` / `getTopmostParentOfTypeById` / `getContextOfTypeById` / `treeWalkUpById` / `getDeepestFirstById` / `getDeepestLastById` / `isAncestorById` / `getDepthById` / `findCommonContextById` / `findElementOfClassAtOffsetById` |
| 5 PsiTreeUtil 扩展 | 49–53 | `nextLeafById` / `prevLeafById` / `nextCodeLeafById` / `nextVisibleLeafById` / `collectElementsById` |

**编码约定**（纯整数响应帧 `[status][count][u64...]`）：
- bool → 单槽 1/0；int 标量 → 单 u64；TextRange → 两槽 [start,end]；id/元素 → nodeId；id[] → nodeId[]。
- `findChildrenOfAnyTypeById` 的可变 typeId 列表用 `args[1..]`（首槽是元素 id）。
- `strict` 参数用 0/1 传入。
- typeId 过滤类按硬切树 elementType `"TYPE_<id>"` 数字匹配（原生 wrapper 元素无语言子类，无法按 `Class<T>` 匹配）。

**实测验收**（`run_psi_api_verify.sh`，IDEA 2026.2 + JDK25）：
- `PsiApiAlignmentTest`（Simple 原生树，批次 1–3 + 批次 4–5 非 typeId 方法）：4/4 通过，与真实 PSI 直调逐项对拍。
- `PsiApiTypeFilterTest`（生产 Snapshot 树，真实数字 typeId）：通过，`findChildOfType`/`parentOfType`/`countChildrenOfType`/`treeWalkUp`/`findElementOfClassAtOffset` 等在 FUNCTION(2)/IDENTIFIER(7) 上验证。
- 全量回归：Go 全绿；byId 16/16；硬切 2/2；跨进程真实树 6/6；语义生态全绿。

**更新后覆盖口径**：PsiElement 通用只读层 🔵 可对齐方法已从"待补"变为"已补"；
`PsiTreeUtil` 常用只读工具（findChild/parentOfType/deepest/ancestor/depth/commonContext/leaf/collect）
已补齐。仍不入协议的：字符串类（getText/getName/getCanonicalText，Snapshot 本地读）、
宿主对象类（getProject/getManager/getLanguage/visitor）、写操作（add/delete/replace/setName，走 RPC/换代）。
`getReferencesById` 的全树 O(n) 扫描性能短板仍在（§10），与本次方法集补齐正交。
