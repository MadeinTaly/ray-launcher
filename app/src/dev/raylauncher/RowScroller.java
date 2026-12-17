package dev.raylauncher;

import android.content.Context;
import android.widget.HorizontalScrollView;

/** Sideways row of cards: not focusable itself, no fade drawn. */
final class RowScroller extends HorizontalScrollView {
    RowScroller(Context c) { super(c); setFocusable(false); }
    @Override protected float getLeftFadingEdgeStrength() { return 0; }
    @Override protected float getRightFadingEdgeStrength() { return 0; }
}
