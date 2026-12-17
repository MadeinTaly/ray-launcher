package dev.raylauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.view.View;

/** The arrow itself, drawn once with its tip at (hot, hot). */
final class PointerArrow extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();
    private final Drawable systemArrow;
    final float hot;
    private final float d;
    PointerArrow(Context context, float d) {
        super(context);
        this.d = d;
        hot = 5 * d;
        Drawable icon = null;
        int id = getResources().getIdentifier("pointer_arrow", "drawable", "android");
        if (id != 0) try { icon = getResources().getDrawable(id, context.getTheme()); }
        catch (RuntimeException ignored) { }
        systemArrow = icon;
    }
    @Override protected void onDraw(Canvas canvas) {
        if (systemArrow != null) {
            systemArrow.setBounds(0, 0, systemArrow.getIntrinsicWidth(), systemArrow.getIntrinsicHeight());
            systemArrow.draw(canvas);
            return;
        }
        float px = hot, py = hot;
        arrow.reset();
        arrow.moveTo(px, py);
        arrow.lineTo(px, py + 22 * d);
        arrow.lineTo(px + 6 * d, py + 17 * d);
        arrow.lineTo(px + 10 * d, py + 25 * d);
        arrow.lineTo(px + 14 * d, py + 23 * d);
        arrow.lineTo(px + 10 * d, py + 15 * d);
        arrow.lineTo(px + 18 * d, py + 15 * d);
        arrow.close();
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2 * d);
        paint.setColor(Color.BLACK);
        canvas.drawPath(arrow, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        canvas.drawPath(arrow, paint);
    }
}
