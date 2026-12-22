package dev.raylauncher;

import android.content.Context;
import android.graphics.Rect;
import android.widget.ScrollView;

/** Whole-screen grid of cards: fades at the edges, and keeps the name under the focused card in view with it. */
final class GridScroller extends ScrollView {
    private final int below;

    GridScroller(Context c, int fade, int below) {
        super(c);
        this.below = below;
        setFocusable(false);
        setVerticalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setVerticalFadingEdgeEnabled(true);
        setFadingEdgeLength(fade);
        setClipChildren(false);
    }

    @Override protected int computeScrollDeltaToGetChildRectOnScreen(Rect card) {
        card.bottom += below;
        return super.computeScrollDeltaToGetChildRectOnScreen(card);
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        setClipBounds(new Rect(0, 0, w, h)); // the home does not clip its rows: without this the cards slide over the heading
    }
}
