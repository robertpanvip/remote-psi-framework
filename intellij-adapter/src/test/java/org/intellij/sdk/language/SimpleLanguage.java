// 对照基准 stub：官方 SimpleLanguage 的等价最小实现。
// 官方实现仅 `super("Simple")` + INSTANCE 单例；为减少依赖（避免拖入
// FileType/Icons/FileDocumentManager），这里保留同样的 Language ID 与单例。
// Lexer/Parser/Types 均为 JetBrains 官方逐字源码。
package org.intellij.sdk.language;

import com.intellij.lang.Language;

public class SimpleLanguage extends Language {
    public static final SimpleLanguage INSTANCE = new SimpleLanguage();

    private SimpleLanguage() {
        super("Simple");
    }
}
