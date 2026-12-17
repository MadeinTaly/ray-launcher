package dev.raylauncher;

import android.view.View;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

final class FocusRoutes {
    /** Focusable views and their rectangle (fractions of the screen), for explicit D-pad routes. */
    private final HashMap<View, float[]> spots = new HashMap<>();
    final HashSet<View> freeHoriz = new HashSet<>();

    void spot(View view, float[] rect) {
        if (view.getId() == View.NO_ID) view.setId(View.generateViewId());
        spots.put(view, rect);
    }

    void forget(View tile) {
        spots.remove(tile);
        freeHoriz.remove(tile);
    }

    /**
     * D-pad routes by geometry instead of the framework's guess: the nearest focusable view in each direction,
     * the vertical or horizontal offset weighted so that rows stay rows. No neighbour: the view keeps the focus.
     */
    void wire() {
        ArrayList<View> list = new ArrayList<>();
        for (View v : spots.keySet()) if (v.getVisibility() != View.GONE) list.add(v);
        for (View v : list) {
            View[] best = nearest(v, list);
            v.setNextFocusUpId(best[0] == null ? v.getId() : best[0].getId());
            v.setNextFocusDownId(best[1] == null ? v.getId() : best[1].getId());
            if (freeHoriz.contains(v)) continue; // scrolling rows: the framework moves along them
            v.setNextFocusLeftId(best[2] == null ? v.getId() : best[2].getId());
            v.setNextFocusRightId(best[3] == null ? v.getId() : best[3].getId());
        }
    }

    private View[] nearest(View v, ArrayList<View> list) {
        float[] a = spots.get(v);
        float cx = (a[0] + a[2] / 2) * 16, cy = (a[1] + a[3] / 2) * 9;
        View[] best = new View[4]; // up, down, left, right
        float[] score = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE};
        for (View o : list) {
            if (o == v) continue;
            float[] b = spots.get(o);
            float dx = (b[0] + b[2] / 2) * 16 - cx, dy = (b[1] + b[3] / 2) * 9 - cy;
            float[] cost = {-dy > .3f ? -dy + 2 * Math.abs(dx) : -1, dy > .3f ? dy + 2 * Math.abs(dx) : -1,
                    Math.abs(dy) < 1.5f && -dx > .5f ? -dx + 3 * Math.abs(dy) : -1, Math.abs(dy) < 1.5f && dx > .5f ? dx + 3 * Math.abs(dy) : -1}; // left and right stay on their line
            for (int d = 0; d < 4; d++) if (cost[d] >= 0 && cost[d] < score[d]) { score[d] = cost[d]; best[d] = o; }
        }
        return best;
    }
}
