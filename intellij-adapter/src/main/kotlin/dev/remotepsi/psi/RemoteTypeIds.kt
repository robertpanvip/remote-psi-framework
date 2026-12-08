// 协议级 typeId 常量（硬切后扩展点使用的中立常量类）。
//
// 这些 typeId 由 Go tree.Parse 定义（runtime-go/tree/nodeid.go），与语言实现无关。
// 从旧 RemotePsiFactory 搬出，避免迁移后的扩展点仍需编译依赖影子 PSI 工厂。
// 原生树 elementType 名为 "TYPE_<id>"，RemotePsiContext.typeIdOf() 可解析。
package dev.remotepsi.psi

object RemoteTypeIds {
    const val TYPE_FILE: Int = 1
    const val TYPE_FUNCTION: Int = 2
    const val TYPE_PARAM_LIST: Int = 3
    const val TYPE_PARAM: Int = 4
    const val TYPE_BLOCK: Int = 5
    const val TYPE_RETURN: Int = 6
    const val TYPE_IDENTIFIER: Int = 7
    const val TYPE_NUMBER: Int = 8
    const val TYPE_WHITESPACE: Int = 9
}
