package dev.raylauncher;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.nayuki.qrcodegen.QrCode;

/** The pairing popup of the home: a big QR and the 4-digit code, side by side. */
final class PairingDialog {
    private final RayLauncherActivity activity;
    private AlertDialog pairDialog;
    private TextView pairCodeView;

    PairingDialog(RayLauncherActivity activity) { this.activity = activity; }

    boolean isOpen() { return pairDialog != null; }

    void dismiss() { if (pairDialog != null) pairDialog.dismiss(); }

    private final Runnable pairRenew = new Runnable() {
        @Override public void run() {
            if (pairDialog == null) return;
            String code = DimService.PAIR.renew(System.currentTimeMillis());
            if (code == null) { pairDialog.dismiss(); return; } // a phone opened it: not renewed
            if (pairCodeView != null) pairCodeView.setText(code);
            activity.main.postDelayed(this, PinGate.TTL + 200);
        }
    };

    /** A phone opened or finished the pairing window: follows it with the popup, shown over whatever is on the home. */
    final Runnable pairWindow = new Runnable() {
        @Override public void run() {
            if (RayLauncherActivity.active != activity || activity.isFinishing() || activity.isDestroyed()) return;
            String code = DimService.pairCode();
            if (code == null) { if (pairDialog != null) pairDialog.dismiss(); }
            else if (pairDialog == null) show(null);
            else if (pairCodeView != null) pairCodeView.setText(code);
        }
    };

    private String pairingUrl() {
        String ip = RemoteServer.localIp();
        return ip == null ? null : "http://" + ip + ":" + RemoteServer.PORT + "/ray#k=" + DimService.pairingKey(activity.prefs);
    }

    /**
     * The code works only while this is open and is renewed if the popup outlives it. Opened from the home or by a
     * phone that tapped this TV (DimService.pairListener).
     */
    void show(String hint) {
        String url = pairingUrl();
        String code = DimService.PAIR.startLocal(System.currentTimeMillis());
        if (activity.showingDialog != null) activity.showingDialog.dismiss();
        LinearLayout content = content(url, code, hint);
        final AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(activity.copy("Pair a phone", "Collega un telefono")).setView(content)
                .setPositiveButton(activity.copy("Close", "Chiudi"), null).create();
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface dismissed) {
                if (activity.showingDialog == dialog) activity.showingDialog = null;
                if (pairDialog == dialog) {
                    pairDialog = null;
                    pairCodeView = null;
                    activity.main.removeCallbacks(pairRenew);
                    DimService.PAIR.close();
                }
            }
        });
        activity.showingDialog = dialog;
        pairDialog = dialog;
        activity.main.removeCallbacks(pairRenew);
        activity.main.postDelayed(pairRenew, PinGate.TTL + 200);
        activity.dialogs.show(dialog);
    }

    private LinearLayout content(String url, String code, String hint) {
        float unit = activity.unit;
        LinearLayout content = new LinearLayout(activity);
        content.setGravity(Gravity.CENTER_VERTICAL);
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density); // in line with the title
        content.setPadding(pad, pad / 2, pad, 0);
        if (url != null) {
            ImageView qr = new ImageView(activity);
            qr.setBackgroundColor(Color.WHITE);
            int quiet = Math.round(10 * unit);
            qr.setPadding(quiet, quiet, quiet, quiet);
            qr.setImageBitmap(qrBitmap(url));
            content.addView(qr, new LinearLayout.LayoutParams(Math.round(240 * unit), Math.round(240 * unit)));
        }
        LinearLayout side = new LinearLayout(activity);
        side.setOrientation(LinearLayout.VERTICAL);
        side.setPadding(url == null ? 0 : Math.round(32 * unit), 0, 0, 0);
        TextView message = activity.stockText(url == null ? activity.copy("Connect the TV to Wi-Fi to pair a phone", "Connetti la TV al Wi-Fi per collegare un telefono")
                : hint != null ? hint : activity.copy("Scan with the phone, or open RAY on the phone, choose this TV and type the code",
                "Inquadra col telefono, oppure apri RAY sul telefono, scegli questa TV e scrivi il codice"), 22, Fonts.regular(activity), activity.TEXT);
        message.setMaxWidth(Math.round(400 * unit));
        side.addView(message);
        pairCodeView = activity.stockText(url == null || code == null ? "" : code, 72, Fonts.display(activity, 500), activity.TEXT);
        pairCodeView.setLetterSpacing(.12f);
        pairCodeView.setPadding(0, Math.round(16 * unit), 0, 0);
        side.addView(pairCodeView);
        content.addView(side);
        return content;
    }

    private Bitmap qrBitmap(String value) {
        if (RayDemo.on(activity)) value = "https://example.com/ray"; // demo: the pairing code must not carry the real address
        QrCode code = QrCode.encodeText(value, QrCode.Ecc.MEDIUM);
        int border = 4, size = code.size + border * 2;
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++)
            pixels[y * size + x] = code.getModule(x - border, y - border) ? Color.BLACK : Color.WHITE;
        return Bitmap.createScaledBitmap(Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888), size * 5, size * 5, false);
    }
}
