package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;

/** Runtime-selectable icon pack (Tabler / Lucide / Phosphor) for key UI icons. */
public final class IconPack {
    public static final String TABLER = "tabler";
    public static final String LUCIDE = "lucide";
    public static final String PHOSPHOR = "phosphor";
    private static final String PREF = "ui_prefs";
    private static final String KEY = "icon_pack";

    private IconPack() {}

    @NonNull public static String get(@NonNull Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY, LUCIDE);
    }

    public static void set(@NonNull Context ctx, @NonNull String pack) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, pack).apply();
    }

    public static void applyToActivity(@NonNull Activity a) {
        setIf(a, android.R.id.content, 0, null); // no-op anchor
        setBtnIf(a, com.haligali.messenger.R.id.back, back(a));
    }

    public static int navWall(@NonNull Context ctx) { return pick(ctx, "ic_wall"); }
    public static int navChats(@NonNull Context ctx) { return pick(ctx, "ic_chats"); }
    public static int navSpaces(@NonNull Context ctx) { return pick(ctx, "ic_spaces"); }
    public static int navShop(@NonNull Context ctx) { return pick(ctx, "ic_shop"); }
    public static int navProfile(@NonNull Context ctx) { return pick(ctx, "ic_profile"); }
    public static int navSettings(@NonNull Context ctx) { return pick(ctx, "ic_settings"); }
    public static int back(@NonNull Context ctx) { return pick(ctx, "ic_back"); }

    private static int pick(Context ctx, String base) {
        String pack = get(ctx);
        String name = base + "_" + pack;
        int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
        if (id == 0) id = ctx.getResources().getIdentifier(base + "_tabler", "drawable", ctx.getPackageName());
        if (id == 0) id = ctx.getResources().getIdentifier(base, "drawable", ctx.getPackageName());
        return id;
    }

    private static void setIf(Activity a, int rootId, int viewId, Object unused) { /* reserved */ }
    private static void setBtnIf(Activity a, int viewId, int drawableId) {
        if (drawableId == 0) return;
        View v = a.findViewById(viewId);
        if (v instanceof ImageButton) ((ImageButton) v).setImageResource(drawableId);
        else if (v instanceof ImageView) ((ImageView) v).setImageResource(drawableId);
    }
}
