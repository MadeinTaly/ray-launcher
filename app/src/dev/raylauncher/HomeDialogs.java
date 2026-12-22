package dev.raylauncher;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;

/** The dialogs of the home (search, manage apps, app menu) and their look. */
final class HomeDialogs {
    private final RayLauncherActivity activity;

    HomeDialogs(RayLauncherActivity activity) { this.activity = activity; }

    /** Long press (or Menu) on an app card: everything you can do with it, in words. */
    void showAppMenu(final AppEntry a) {
        boolean pinned = java.util.Arrays.asList(activity.prefs.getString("ray_pinned", "").split("\\n")).contains(a.packageName);
        final boolean hidden = AppCatalog.hidden(activity).contains(a.packageName);
        final ArrayList<String> items = new ArrayList<>(java.util.Arrays.asList(activity.copy("Open", "Apri"),
                pinned ? activity.copy("Remove from the start of the row", "Togli dall'inizio della riga") : activity.copy("Move to the start of the row", "Metti all'inizio della riga"),
                hidden ? activity.copy("Show again", "Mostra di nuovo") : activity.copy("Hide", "Nascondi"), activity.copy("App info", "Informazioni app")));
        if ((a.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 || (a.flags & android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) items.add(activity.copy("Uninstall", "Disinstalla")); // Android refuses for a system app without updates
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(a.name).setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int which) {
                Uri uri = Uri.parse("package:" + a.packageName);
                try {
                    if (which == 0) activity.launch(a.packageName);
                    else if (which == 1) togglePin(a.packageName);
                    else if (which == 2) setHidden(a, !hidden);
                    else activity.startActivity(new Intent(which == 3 ? Settings.ACTION_APPLICATION_DETAILS_SETTINGS : Intent.ACTION_DELETE, uri));
                } catch (RuntimeException unavailable) { RayDebug.log("app menu: " + unavailable); }
            }
        }).setNegativeButton(activity.copy("Close", "Chiudi"), null).create();
        track(dialog);
        show(dialog);
    }

    private void setHidden(AppEntry a, boolean hide) {
        java.util.Set<String> hidden = AppCatalog.hidden(activity);
        if (hide) hidden.add(a.packageName); else hidden.remove(a.packageName);
        activity.prefs.edit().putStringSet("ray_hidden", hidden).apply();
        android.widget.Toast.makeText(activity, a.name + ": " + (hide ? activity.copy("hidden. Find it in All apps, Hidden", "nascosta. La trovi in Tutte le app, Nascoste")
                : activity.copy("visible again", "di nuovo visibile")), android.widget.Toast.LENGTH_LONG).show();
        activity.updateRows();
        RayHomeFeed.invalidate();
        RaySocket.stateChanged();
    }

    /** Pins an app to the start of the row, or unpins it. */
    private void togglePin(String pkg) {
        ArrayList<String> pinned = new ArrayList<>();
        for (String p : activity.prefs.getString("ray_pinned", "").split("\\n")) if (!p.isEmpty()) pinned.add(p);
        boolean pin = !pinned.remove(pkg);
        if (pin) pinned.add(0, pkg);
        activity.prefs.edit().putString("ray_pinned", android.text.TextUtils.join("\n", pinned)).apply();
        AppEntry a = activity.catalog.find(pkg);
        android.widget.Toast.makeText(activity, (a == null ? pkg : a.name) + ": " + (pin ? activity.copy("pinned to the home", "fissata in home")
                : activity.copy("unpinned", "non pi\u00f9 fissata")), android.widget.Toast.LENGTH_SHORT).show();
        RayDebug.log((pin ? "pin " : "unpin ") + pkg);
        activity.updateRows();
    }

    void showSearch() {
        final EditText query = new EditText(activity);
        query.setSingleLine(true);
        query.setHint(activity.copy("A film, a show, an app", "Un film, una serie, un'app"));
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        query.setTextColor(activity.TEXT);
        query.setHintTextColor(activity.MUTED);
        final AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(activity.copy("Search", "Cerca"))
                .setView(query).setNegativeButton(activity.copy("Cancel", "Annulla"), null).create();
        dialog.setButton(AlertDialog.BUTTON_POSITIVE, activity.copy("Search", "Cerca"), new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int which) { activity.runSearch(query.getText().toString()); }
        });
        if (activity.canSpeak())
            dialog.setButton(AlertDialog.BUTTON_NEUTRAL, activity.copy("Speak", "Parla"), new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int which) { activity.startVoice(); }
            });
        query.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int action, KeyEvent e) {
                activity.runSearch(v.getText().toString());
                dialog.dismiss();
                return true;
            }
        });
        track(dialog);
        dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        query.requestFocus();
        show(dialog);
    }

    /** The dialog is the one the remote keys go to, until it is dismissed. */
    private void track(final AlertDialog dialog) {
        activity.showingDialog = dialog;
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override public void onDismiss(android.content.DialogInterface dismissed) {
                if (activity.showingDialog == dismissed) activity.showingDialog = null;
            }
        });
    }

    void show(AlertDialog dialog) {
        dialog.show();
        styleDialog(dialog);
    }

    /** Translucent dark glass panel, accent focus highlight. */
    private void styleDialog(AlertDialog d) {
        android.view.Window win = d.getWindow();
        if (win == null) return;
        int accent = activity.skin.ring;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(248, 20, 22, 28));
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), Color.argb(28, 255, 255, 255));
        win.setBackgroundDrawable(bg);
        final android.view.Window shown = win;
        win.getDecorView().post(new Runnable() { @Override public void run() { // a long list must not touch the screen edges
            int max = Math.round(activity.getResources().getDisplayMetrics().heightPixels * .86f);
            if (shown.getDecorView().getHeight() > max) shown.setLayout(shown.getAttributes().width, max);
        } });
        View decor = win.getDecorView();
        Fonts.apply(decor);
        styleTexts(decor);
        ListView list = d.getListView();
        if (list != null) list.setSelector(focusRing(accent, 26, 12));
        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL}) {
            Button b = d.getButton(which);
            if (b != null) styleButton(b, accent);
        }
    }

    private void styleTexts(View decor) {
        View title = decor.findViewById(activity.getResources().getIdentifier("alertTitle", "id", "android"));
        if (title instanceof TextView) {
            ((TextView) title).setTextColor(activity.TEXT);
            ((TextView) title).setTextSize(22);
            ((TextView) title).setTypeface(Fonts.bold(activity));
        }
        View message = decor.findViewById(android.R.id.message);
        if (message instanceof TextView) ((TextView) message).setTextColor(activity.TEXT);
    }

    private void styleButton(Button b, int accent) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focusRing(accent, 26, 24));
        states.addState(new int[]{android.R.attr.state_pressed}, focusRing(accent, 26, 24));
        states.addState(new int[0], new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        b.setBackground(states);
        b.setAllCaps(false);
        b.setTextColor(activity.TEXT);
        b.setTypeface(Fonts.bold(activity));
    }

    private GradientDrawable focusRing(int accent, int alpha, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.argb(alpha, Color.red(accent), Color.green(accent), Color.blue(accent)));
        g.setStroke(dp(2), accent);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}
