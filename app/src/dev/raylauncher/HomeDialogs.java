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
import java.util.Collections;

/** The dialogs of the home (search, manage apps, app menu) and their look. */
final class HomeDialogs {
    private final RayLauncherActivity activity;

    HomeDialogs(RayLauncherActivity activity) { this.activity = activity; }

    /** Every app by name; OK on one opens its menu. */
    void showManageApps() {
        final ArrayList<AppEntry> list = new ArrayList<>(activity.catalog.apps);
        final java.text.Collator order = java.text.Collator.getInstance();
        Collections.sort(list, new java.util.Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) { return order.compare(a.name, b.name); }
        });
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) names[i] = list.get(i).name;
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(activity.copy("Manage apps", "Gestisci le app")).setItems(names, new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int which) { showAppMenu(list.get(which)); }
        }).setNegativeButton(activity.copy("Close", "Chiudi"), null).create();
        track(dialog);
        show(dialog);
    }

    /** Long press (or Menu) on an app card: everything you can do with it, in words. */
    void showAppMenu(final AppEntry a) {
        boolean pinned = java.util.Arrays.asList(activity.prefs.getString("ray_pinned", "").split("\\n")).contains(a.packageName);
        String[] items = {activity.copy("Open", "Apri"), pinned ? activity.copy("Remove from the start of the row", "Togli dall'inizio della riga") : activity.copy("Move to the start of the row", "Metti all'inizio della riga"),
                activity.copy("App info", "Informazioni app"), activity.copy("Uninstall", "Disinstalla")};
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(a.name).setItems(items, new android.content.DialogInterface.OnClickListener() {
            @Override public void onClick(android.content.DialogInterface d, int which) {
                Uri uri = Uri.parse("package:" + a.packageName);
                try {
                    if (which == 0) activity.launch(a.packageName);
                    else if (which == 1) togglePin(a.packageName);
                    else activity.startActivity(new Intent(which == 2 ? Settings.ACTION_APPLICATION_DETAILS_SETTINGS : Intent.ACTION_DELETE, uri));
                } catch (RuntimeException unavailable) { RayDebug.log("app menu: " + unavailable); }
            }
        }).setNegativeButton(activity.copy("Close", "Chiudi"), null).create();
        track(dialog);
        show(dialog);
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
        int accent = Color.WHITE; // the home's focus look: a white ring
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
