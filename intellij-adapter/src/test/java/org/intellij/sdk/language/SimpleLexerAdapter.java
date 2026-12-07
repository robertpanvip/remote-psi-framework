// 对照基准 stub：官方 SimpleLexerAdapter 的逐字等价实现（官方仅
// `super(new SimpleLexer(null))`），用 FlexAdapter 包装官方 JFlex lexer。
package org.intellij.sdk.language;

import com.intellij.lexer.FlexAdapter;

public class SimpleLexerAdapter extends FlexAdapter {
    public SimpleLexerAdapter() {
        super(new SimpleLexer(null));
    }
}
