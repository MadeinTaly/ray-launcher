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
    private boolean glow;
    private RaySkin stockSkin;
    private float u;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();

    CardView(Context c, RaySkin skin, float unit) {
        super(c);
        setWillNotDraw(false);
        stockSkin = skin;
        u = unit;
        final float r = skin.cardRadius * unit;
        if (Build.VERSION.SDK_INT >= 28) { setOutlineSpotShadowColor(skin.ring); setOutlineAmbientShadowColor(skin.ring); }
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), r); }
        });
    }

    void setFocusLook(boolean focused) {
        glow = focused;
        setElevation(focused ? 18 * u : 0);
        setAlpha(focused ? 1f : stockSkin.dim);
        invalidate();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (progress >= 0) {
            float bar = 5 * u, w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(110, 0, 0, 0));
            canvas.drawRect(0, h - bar, w, h, paint);
            paint.setColor(stockSkin.ring);
            canvas.drawRect(0, h - bar, w * Math.min(1f, progress), h, paint);
        }
        if (glow) {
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
