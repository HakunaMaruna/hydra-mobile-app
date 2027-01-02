package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.widget.SwitchCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.ChatFolder;
import com.haligali.messenger.util.FoldersStore;
import com.haligali.messenger.util.FoldersSync;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Create/edit a chat folder: live pill preview, name, icon, pill color,
 * auto rules (chat types, unread-only, include archive) and explicit
 * include/exclude chat pickers. Mirrors Telegram's folder editor flow in the
 * app's own visual language.
 */
public class FolderEditActivity extends BaseActivity {
    public static final String EXTRA_FOLDER_ID = "folderId";
    public static final String EXTRA_PEER = "peer";

    private static final String[] ICONS = {
            "", "💼", "🏠", "👥", "📢", "🤖", "⭐", "❤️", "🎮", "📚", "💰", "🛒",
            "✈️", "🍔", "⚽", "🎵", "🔥", "🌙", "☀️", "💬", "📌", "🎬", "🧠", "🐾", "🎁"
    };
    private static final String[] COLORS = {
            "#20A56A", "#3B82F6", "#8B5CF6", "#EC4899", "#EF4444", "#F59E0B",
            "#10B981", "#06B6D4", "#6366F1", "#64748B", "#84CC16", "#F97316"
    };

    private String folderId;
    private String icon = "";
    private String color = ChatFolder.DEFAULT_COLOR;
    private final Set<String> types = new LinkedHashSet<>();
    private boolean unreadOnly = false;
    private boolean includeArchived = false;
    private final List<String> includeChats = new ArrayList<>();
    private final List<String> excludeChats = new ArrayList<>();

    private EditText nameInput;
    private TextView preview;
    private LinearLayout iconRow;
    private LinearLayout colorRow;
    private LinearLayout typeChips;
    private TextView includeCount;
    private TextView excludeCount;
    private SwitchCompat unreadSwitch;
    private SwitchCompat archivedSwitch;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_folder_edit);
        folderId = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_FOLDER_ID);
        String prePeer = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PEER);

        nameInput = findViewById(R.id.editName);
        preview = findViewById(R.id.editPreview);
        iconRow = findViewById(R.id.editIconRow);
        colorRow = findViewById(R.id.editColorRow);
        typeChips = findViewById(R.id.editTypeChips);
        includeCount = findViewById(R.id.editIncludeCount);
        excludeCount = findViewById(R.id.editExcludeCount);
        unreadSwitch = findViewById(R.id.editUnread);
        archivedSwitch = findViewById(R.id.editArchived);

        ChatFolder existing = folderId == null ? null : FoldersStore.get(this, folderId);
        if (existing != null) {
            nameInput.setText(existing.name);
            icon = existing.icon;
            color = existing.color;
            types.addAll(existing.includeTypes);
            unreadOnly = existing.unreadOnly;
            includeArchived = existing.includeArchived;
            includeChats.addAll(existing.includeChats);
            excludeChats.addAll(existing.excludeChats);
        } else if (prePeer != null && !prePeer.isEmpty()) {
            String p = ChatFolder.normPeer(prePeer);
            if (!p.isEmpty()) includeChats.add(p);
        }

        TextView title = findViewById(R.id.editTitle);
        title.setText(existing == null ? R.string.folder_edit_title_new : R.string.folder_edit_title);
        if (findViewById(R.id.back) != null) findViewById(R.id.back).setOnClickListener(v -> finish());
        TextView save = findViewById(R.id.editSave);
        styleSaveButton(save);
        save.setOnClickListener(v -> save());
        TextView delete = findViewById(R.id.editDelete);
        if (existing != null) {
            delete.setVisibility(View.VISIBLE);
            delete.setOnClickListener(v -> confirmDelete(existing));
        }

        nameInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { updatePreview(); }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        unreadSwitch.setChecked(unreadOnly);
        unreadSwitch.setOnCheckedChangeListener((b, checked) -> unreadOnly = checked);
        archivedSwitch.setChecked(includeArchived);
        archivedSwitch.setOnCheckedChangeListener((b, checked) -> includeArchived = checked);

        findViewById(R.id.editIncludeChats).setOnClickListener(v -> pickChats(true));
        findViewById(R.id.editExcludeChats).setOnClickListener(v -> pickChats(false));

        renderIcons();
        renderColors();
        renderTypeChips();
        renderCounts();
        updatePreview();
    }

    private void styleSaveButton(TextView save) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(getResources().getColor(R.color.hg_primary));
        save.setBackground(new RippleDrawable(
                ColorStateList.valueOf(getResources().getColor(R.color.hg_ripple)), bg, null));
        save.setTextColor(getResources().getColor(R.color.hg_on_primary));
    }

    private void renderIcons() {
        iconRow.removeAllViews();
        renderVectorIcons();
        renderEmojiIcons();
    }

    /** Vector options first: monochrome drawables stored as {@code "vec:<key>"}. */
    private void renderVectorIcons() {
        CharSequence[] names = getResources().getTextArray(R.array.folder_vector_icon_names);
        for (int i = 0; i < FolderIcons.VECTOR_KEYS.length; i++) {
            final String key = FolderIcons.VECTOR_KEYS[i];
            final String value = FolderIcons.VECTOR_PREFIX + key;
            boolean sel = value.equals(icon);
            FrameLayout cell = new FrameLayout(this);
            cell.setBackground(iconCellBg(sel));
            ImageView glyph = new ImageView(this);
            glyph.setImageResource(FolderIcons.resForKey(key));
            glyph.setImageTintList(ColorStateList.valueOf(
                    getResources().getColor(sel ? R.color.hg_primary : R.color.text_primary)));
            cell.addView(glyph, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            if (i < names.length) cell.setContentDescription(names[i]);
            cell.setOnClickListener(v -> { icon = value; renderIcons(); updatePreview(); });
            addIconCell(cell);
        }
    }

    private void renderEmojiIcons() {
        for (final String opt : ICONS) {
            TextView tv = new TextView(this);
            tv.setText(opt.isEmpty() ? "—" : opt);
            tv.setTextSize(opt.isEmpty() ? 14f : 20f);
            tv.setGravity(Gravity.CENTER);
            tv.setContentDescription(opt.isEmpty() ? getString(R.string.folder_no_icon) : opt);
            tv.setBackground(iconCellBg(opt.equals(icon)));
            tv.setOnClickListener(v -> { icon = opt; renderIcons(); updatePreview(); });
            addIconCell(tv);
        }
    }

    /** 42dp round option background; the selected option gets the primary stroke. */
    private GradientDrawable iconCellBg(boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(getResources().getColor(selected ? R.color.hg_primary_container : R.color.hg_surface_2));
        if (selected) bg.setStroke(dp(2), getResources().getColor(R.color.hg_primary));
        return bg;
    }

    private void addIconCell(View cell) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(42), dp(42));
        lp.setMarginEnd(dp(8));
        iconRow.addView(cell, lp);
    }

    private void renderColors() {
        colorRow.removeAllViews();
        int current = parseColor(color);
        for (String hex : COLORS) {
            int c = parseColor(hex);
            View dot = new View(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(c);
            boolean sel = c == current;
            if (sel) bg.setStroke(dp(3), getResources().getColor(R.color.text_primary));
            dot.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(34), dp(34));
            lp.setMarginEnd(dp(10));
            dot.setLayoutParams(lp);
            dot.setContentDescription(getString(R.string.folder_color_item,
                    java.util.Arrays.asList(COLORS).indexOf(hex) + 1));
            dot.setOnClickListener(v -> { color = hex; renderColors(); updatePreview(); });
            colorRow.addView(dot);
        }
    }

    private void renderTypeChips() {
        typeChips.removeAllViews();
        String[] keys = ChatFolder.TYPE_KEYS;
        int[] labels = {R.string.folder_type_direct, R.string.folder_type_group,
                R.string.folder_type_channel, R.string.folder_type_bot};
        for (int i = 0; i < keys.length; i++) {
            final String key = keys[i];
            boolean sel = types.contains(key);
            TextView tv = new TextView(this);
            tv.setText(labels[i]);
            tv.setTextSize(13f);
            tv.setPadding(dp(14), dp(7), dp(14), dp(7));
            tv.setTextColor(getResources().getColor(sel ? R.color.hg_primary_text : R.color.text_secondary));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(16));
            bg.setColor(getResources().getColor(sel ? R.color.hg_primary_container : R.color.hg_surface_2));
            if (sel) bg.setStroke(dp(1), getResources().getColor(R.color.hg_primary));
            tv.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(getResources().getColor(R.color.hg_ripple)), bg, null));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(8));
            tv.setLayoutParams(lp);
            tv.setOnClickListener(v -> {
                if (!types.remove(key)) types.add(key);
                renderTypeChips();
            });
            typeChips.addView(tv);
        }
    }

    private void renderCounts() {
        includeCount.setText(includeChats.isEmpty() ? getString(R.string.folder_none_selected)
                : getString(R.string.folder_selected_count, includeChats.size()));
        excludeCount.setText(excludeChats.isEmpty() ? getString(R.string.folder_none_selected)
                : getString(R.string.folder_selected_count, excludeChats.size()));
    }

    private void updatePreview() {
        String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) name = getString(R.string.folder_name_label);
        int bg = parseColor(color);
        int fg = contrastColor(bg);
        preview.setText(FolderIcons.labelWithIcon(this, icon, name, fg));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(18));
        shape.setColor(bg);
        preview.setBackground(shape);
        preview.setTextColor(fg);
    }

    /** Multi-select picker for explicit include/exclude chat lists. */
    private void pickChats(boolean include) {
        List<Conversation> convs = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null) continue;
            if (ChatStore.isFavoritesPeer(c.peer)) continue;
            if ("events".equals(com.haligali.messenger.util.Usernames.localpart(c.peer))) continue;
            convs.add(c);
            titles.add(c.title != null && !c.title.isEmpty() ? c.title : c.peer);
        }
        List<String> selected = include ? includeChats : excludeChats;
        boolean[] checked = new boolean[convs.size()];
        for (int i = 0; i < convs.size(); i++) {
            checked[i] = selected.contains(ChatFolder.normPeer(convs.get(i).peer));
        }
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(include ? R.string.folder_include_chats : R.string.folder_exclude_chats)
                .setMultiChoiceItems(titles.toArray(new String[0]), checked,
                        (d, which, isChecked) -> checked[which] = isChecked)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.folder_save, (d, w) -> {
                    List<String> now = new ArrayList<>();
                    for (int i = 0; i < convs.size(); i++) {
                        if (checked[i]) now.add(ChatFolder.normPeer(convs.get(i).peer));
                    }
                    if (include) {
                        includeChats.clear();
                        includeChats.addAll(now);
                        excludeChats.removeAll(now);
                    } else {
                        excludeChats.clear();
                        excludeChats.addAll(now);
                        includeChats.removeAll(now);
                    }
                    renderCounts();
                })
                .show();
    }

    private void save() {
        String name = ChatFolder.cleanName(nameInput.getText().toString());
        if (name == null) {
            Toast.makeText(this, R.string.folder_name_required, Toast.LENGTH_SHORT).show();
            return;
        }
        if (FoldersStore.nameTaken(this, name, folderId)) {
            Toast.makeText(this, R.string.folder_name_taken, Toast.LENGTH_SHORT).show();
            return;
        }
        boolean creating = folderId == null;
        String id = creating ? ChatFolder.newId() : folderId;
        ChatFolder folder = new ChatFolder(id, name, icon, color, new ArrayList<>(types),
                unreadOnly, includeArchived, includeChats, excludeChats);
        if (FoldersStore.get(this, id) == null && FoldersStore.list(this).size() >= ChatFolder.MAX_FOLDERS) {
            Toast.makeText(this, getString(R.string.folder_limit_reached, ChatFolder.MAX_FOLDERS),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!FoldersStore.upsert(this, folder)) {
            Toast.makeText(this, getString(R.string.folder_limit_reached, ChatFolder.MAX_FOLDERS),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (creating) FoldersStore.setActive(this, id); // switch to the new folder like Telegram
        FoldersSync.pushAsync(this);
        Toast.makeText(this, R.string.folder_saved, Toast.LENGTH_SHORT).show();
        setResult(RESULT_OK);
        finish();
    }

    private void confirmDelete(ChatFolder f) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.folder_delete)
                .setMessage(getString(R.string.folder_delete_confirm, f.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.folder_delete, (d, w) -> {
                    FoldersStore.remove(this, f.id);
                    FoldersSync.pushAsync(this);
                    setResult(RESULT_OK);
                    finish();
                })
                .show();
    }

    private int parseColor(String hex) {
        try { return Color.parseColor(hex); } catch (Throwable t) { return Color.parseColor(ChatFolder.DEFAULT_COLOR); }
    }

    private int contrastColor(int bg) {
        double lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0;
        return lum > 0.62 ? Color.parseColor("#111113") : Color.WHITE;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
