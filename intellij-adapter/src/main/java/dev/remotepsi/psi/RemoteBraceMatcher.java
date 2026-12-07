package dev.remotepsi.psi;

import com.intellij.lang.BracePair;
import com.intellij.lang.PairedBraceMatcher;
import com.intellij.psi.PsiFile;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 方案 A：括号匹配 EP。基于本地词法的 token 类型，零 RPC。
 */
public final class RemoteBraceMatcher implements PairedBraceMatcher {
    private static final BracePair[] PAIRS = new BracePair[]{
            new BracePair(RemoteTokenTypes.BRACE, RemoteTokenTypes.BRACE, true),
            new BracePair(RemoteTokenTypes.PAREN, RemoteTokenTypes.PAREN, true),
            new BracePair(RemoteTokenTypes.BRACKET, RemoteTokenTypes.BRACKET, true),
    };

    @Override
    public BracePair[] getPairs() { return PAIRS; }

    @Override
    public boolean isPairedBracesAllowedBeforeType(@NotNull IElementType lbraceType,
                                                   @Nullable IElementType contextType) {
        return true;
    }

    @Override
    public int getCodeConstructStart(@NotNull PsiFile file, int openingBraceOffset) {
        return openingBraceOffset;
    }
}
