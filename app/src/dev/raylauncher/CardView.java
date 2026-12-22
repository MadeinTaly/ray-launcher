package dev.raylauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

final class CardView extends FrameLayout {
    float progress = -1;
    /** Written under the card in the grid; null in the rows. */
    android.widget.TextView name;
    private boolean glow;
    private RaySkin stockSkin;
    private float u;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final android.graphics.Path faces = new android.graphics.Path();

    CardView(Context c, RaySkin skin, float unit) {
        super(c);
        setWillNotDraw(false);
        stockSkin = skin;
        u = unit;
        final float r = skin.cardRadius * unit;
        if (Build.VERSION.SDK_INT >= 28) { setOutlineSpotShadowColor(skin.ring); setOutlineAmbientShadowColor(skin.ring); }
        setClipToOutline(!skin.cubeCards()); // the faces of the box are drawn outside the card
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
    }

    void setFocusLook(boolean focused) {
        glow = focused;
        setElevation(focused ? 18 * u : 0);
        if (name != null) name.setTextColor(focused ? stockSkin.textColor : stockSkin.mutedColor);
        invalidate();
    }

    /** The focused card as a lifted box: gradient frame, left and bottom faces filled. */
    private void drawBox(Canvas canvas) {
        float w = getWidth(), h = getHeight(), d = 9 * u, line = 2.5f * u;
        paint.setColor(Color.WHITE); // full alpha: the shader is multiplied by it
        paint.setShader(new android.graphics.LinearGradient(-d, h + d, w, 0, stockSkin.cubeA, stockSkin.cubeB, android.graphics.Shader.TileMode.CLAMP));
        paint.setStyle(Paint.Style.FILL);
        faces.rewind();
        faces.moveTo(0, 0); faces.lineTo(-d, d); faces.lineTo(-d, h + d); faces.lineTo(w - d, h + d); faces.lineTo(w, h); faces.lineTo(0, h); faces.close();
        canvas.drawPath(faces, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(line);
        canvas.drawRect(line / 2, line / 2, w - line / 2, h - line / 2, paint);
        paint.setColor(0x66000000); // the edge between the two faces
        paint.setShader(null);
        paint.setStrokeWidth(u);
        canvas.drawLine(0, h, -d, h + d, paint);
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        // a veil, not alpha: the animated background must not show through the cards
        if (!glow && stockSkin.dim < 1) { // drawRect, not drawColor: with cube cards the canvas is not clipped to the card
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(Math.round(255 * (1 - stockSkin.dim)), Color.red(stockSkin.surface), Color.green(stockSkin.surface), Color.blue(stockSkin.surface)));
            canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
        }
        if (progress >= 0) {
            float bar = 5 * u, w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(110, 0, 0, 0));
            canvas.drawRect(0, h - bar, w, h, paint);
            paint.setColor(stockSkin.ring);
            canvas.drawRect(0, h - bar, w * Math.min(1f, progress), h, paint);
        }
        if (glow && stockSkin.cubeCards()) drawBox(canvas);
        else if (glow) {
            float rw = stockSkin.ringDp * u, r = stockSkin.cardRadius * u;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(rw);
            paint.setColor(stockSkin.ring);
            if (stockSkin.cubeA != 0) paint.setShader(new android.graphics.LinearGradient(0, getHeight(), getWidth(), 0, stockSkin.cubeA, stockSkin.cubeB, android.graphics.Shader.TileMode.CLAMP));
            box.set(rw / 2, rw / 2, getWidth() - rw / 2, getHeight() - rw / 2);
            canvas.drawRoundRect(box, r - rw / 2, r - rw / 2, paint);
            paint.setShader(null);
            if (stockSkin.light) { // dark ring vanishes on dark covers: thin light ring inside it
                paint.setStrokeWidth(u);
                paint.setColor(Color.argb(153, 255, 255, 255));
                box.set(rw + u / 2, rw + u / 2, getWidth() - rw - u / 2, getHeight() - rw - u / 2);
                canvas.drawRoundRect(box, r - rw, r - rw, paint);
            }
        }
    }
}
