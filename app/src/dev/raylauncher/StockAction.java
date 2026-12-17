package dev.raylauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewOutlineProvider;

/** Round action button of the frameless skins: translucent disc, icon from the skin or drawn here. */
final class StockAction extends View {
    private final String kind;
    private final Drawable icon;
    private final RaySkin skin;
    private final float u;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    StockAction(Context c, String kind, Drawable icon, RaySkin skin, float u) {
        super(c);
        this.kind = kind;
        this.icon = icon;
        this.skin = skin;
        this.u = u;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(1.8f * u);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setOval(0, 0, v.getWidth(), v.getHeight()); }
        });
    }

    void focusLook(boolean focused) {
        if (skin.cubeA == 0) setElevation(focused ? 10 * u : 0);
        invalidate();
    }

    /** A wireframe box button, front plus left and bottom faces, stroked with a 45 degree gradient; focused, the faces fill. */
    private void drawCube(Canvas canvas, boolean f) {
        float w = getWidth(), h = getHeight(), d = w * .2f, stroke = 2 * u;
        paint.setStrokeWidth(stroke);
        paint.setColor(Color.WHITE); // full alpha: the shader is multiplied by it
        paint.setShader(new android.graphics.LinearGradient(0, h, w, 0, skin.cubeA, skin.cubeB, android.graphics.Shader.TileMode.CLAMP));
        android.graphics.Path left = new android.graphics.Path(), bottom = new android.graphics.Path();
        left.moveTo(d, 0); left.lineTo(0, d); left.lineTo(0, h); left.lineTo(d, h - d); left.close();
        bottom.moveTo(d, h - d); bottom.lineTo(0, h); bottom.lineTo(w - d, h); bottom.lineTo(w, h - d); bottom.close();
        paint.setStyle(f ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
        canvas.drawPath(left, paint);
        canvas.drawPath(bottom, paint);
        paint.setStyle(Paint.Style.STROKE);
        canvas.drawRect(d, stroke / 2, w - stroke / 2, h - d, paint);
        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x14ffffff);
        canvas.drawRect(d, 0, w, h - d, paint);
        if (icon != null) {
            float cx = (d + w) / 2, cy = (h - d) / 2;
            int s = Math.round(20 * u);
            icon.setBounds(Math.round(cx) - s / 2, Math.round(cy) - s / 2, Math.round(cx) + s / 2, Math.round(cy) + s / 2);
            icon.setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
            icon.draw(canvas);
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        boolean f = isFocused();
        if (skin.cubeA != 0) { drawCube(canvas, f); return; }
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(f ? skin.ring : skin.panelFill);
        canvas.drawCircle(cx, cy, cx, paint);
        int ink = f ? skin.btnFg : skin.textColor;
        if (icon != null) {
            int s = Math.round(22 * u);
            icon.setBounds(Math.round(cx) - s / 2, Math.round(cy) - s / 2, Math.round(cx) + s / 2, Math.round(cy) + s / 2);
            icon.setColorFilter(ink, PorterDuff.Mode.SRC_IN);
            icon.draw(canvas);
            return;
        }
    }
}
