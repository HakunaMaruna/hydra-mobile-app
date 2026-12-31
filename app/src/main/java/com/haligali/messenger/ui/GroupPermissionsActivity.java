package com.haligali.messenger.ui;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.widget.SwitchCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.util.ChannelSettings;

/**
 * Telegram-style "Permissions" screen for a group: granular toggles that decide
 * what regular members may do. Settings are stored per room; the owner can
 * change them, everyone else sees them read-only.
 */
public class GroupPermissionsActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_EDIT = "edit";

    private String roomJid;
    private boolean canEdit;

    private static final class Row {
        final SwitchCompat sw;
        final String key;
        Row(SwitchCompat sw, String key) { this.sw = sw; this.key = key; }
    }

    private final java.util.List<Row> rows = new java.util.ArrayList<>();

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_group_permissions);
        roomJid = getIntent() != null ? getIntent().getStringExtra(EXTRA_JID) : null;
        if (roomJid == null) roomJid = "";
        canEdit = getIntent() != null && getIntent().getBooleanExtra(EXTRA_EDIT, false);

        findViewById(R.id.back).setOnClickListener(v -> finish());

        add(R.id.permSendMessages, ChannelSettings.PERM_SEND_MESSAGES);
        add(R.id.permSendMedia, ChannelSettings.PERM_SEND_MEDIA);
        add(R.id.permSendVoice, ChannelSettings.PERM_SEND_VOICE);
        add(R.id.permSendFiles, ChannelSettings.PERM_SEND_FILES);
        add(R.id.permSendStickers, ChannelSettings.PERM_SEND_STICKERS);
        add(R.id.permSendPolls, ChannelSettings.PERM_SEND_POLLS);
        add(R.id.permSendLinks, ChannelSettings.PERM_SEND_LINKS);
        add(R.id.permAddMembers, ChannelSettings.PERM_ADD_MEMBERS);
        add(R.id.permPinMessages, ChannelSettings.PERM_PIN_MESSAGES);
        add(R.id.permChangeInfo, ChannelSettings.PERM_CHANGE_INFO);

        TextView hint = findViewById(R.id.permHint);
        if (hint != null && !canEdit) {
            hint.setText(R.string.group_permissions_readonly);
        }
    }

    private void add(int viewId, final String key) {
        SwitchCompat sw = findViewById(viewId);
        if (sw == null) return;
        styleSwitch(sw);
        sw.setChecked(ChannelSettings.permission(this, roomJid, key));
        sw.setEnabled(canEdit);
        sw.setOnCheckedChangeListener((btn, checked) -> {
            if (!canEdit) return;
            ChannelSettings.setPermission(this, roomJid, key, checked);
        });
        rows.add(new Row(sw, key));
    }

    private static void styleSwitch(SwitchCompat sw) {
        ColorStateList track = new ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{sw.getContext().getColor(R.color.hg_primary),
                        sw.getContext().getColor(R.color.hg_outline)});
        sw.setTrackTintList(track);
        sw.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
    }
}
