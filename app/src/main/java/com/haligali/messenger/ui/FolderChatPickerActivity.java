package com.haligali.messenger.ui;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChatFolder;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen chat picker for a folder rule ("include chats" / "exclude chats").
 * Search over all chats, tick with the app's round checkboxes, save returns the
 * selected peer list. Replaces the old system multi-choice AlertDialog which
 * looked alien to the app theme and could not be searched.
 */
public class FolderChatPickerActivity extends BaseActivity {
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_SELECTED = "selected";
    public static final String EXTRA_RESULT = "result";

    private static final String STATE_SELECTED = "stateSelected";
    private static final String STATE_QUERY = "stateQuery";

    private EditText search;
    private View clearBtn;
    private TextView empty;
    private TextView subtitle;
    private TextView saveButton;
    private ListView list;
    private Adapter adapter;

    private final List<Conversation> all = new ArrayList<>();
    private final List<Conversation> filtered = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();

    @NonNull
    public static Intent intent(@NonNull Context ctx, @NonNull String title, @NonNull List<String> preselected) {
        Intent i = new Intent(ctx, FolderChatPickerActivity.class);
        i.putExtra(EXTRA_TITLE, title);
        i.putStringArrayListExtra(EXTRA_SELECTED, new ArrayList<>(preselected));
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_folder_chat_picker);

        TextView title = findViewById(R.id.pickerTitle);
        String titleText = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_TITLE);
        if (titleText != null && !titleText.isEmpty()) title.setText(titleText);

        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        empty = findViewById(R.id.empty);
        subtitle = findViewById(R.id.subtitle);
        saveButton = findViewById(R.id.saveSelected);
        list = findViewById(R.id.list);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        if (clearBtn != null) clearBtn.setOnClickListener(v -> {
            search.setText("");
            search.requestFocus();
        });
        saveButton.setOnClickListener(v -> save());

        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= filtered.size()) return;
            String peer = filtered.get(position).peer;
            if (!selected.add(peer)) selected.remove(peer);
            updateHeader();
            adapter.notifyDataSetChanged();
        });

        if (savedInstanceState != null) {
            List<String> saved = savedInstanceState.getStringArrayList(STATE_SELECTED);
            if (saved != null) selected.addAll(saved);
            String q = savedInstanceState.getString(STATE_QUERY, "");
            if (!q.isEmpty() && search != null) search.setText(q);
        } else if (getIntent() != null) {
            List<String> pre = getIntent().getStringArrayListExtra(EXTRA_SELECTED);
            if (pre != null) {
                for (String p : pre) {
                    String n = ChatFolder.normPeer(p);
                    if (!n.isEmpty()) selected.add(n);
                }
            }
        }

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (clearBtn != null) {
                    clearBtn.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
                }
            }
            @Override public void afterTextChanged(android.text.Editable s) {
                applyFilter(s == null ? "" : s.toString());
            }
        });

        loadChats();
        applyFilter(search.getText() == null ? "" : search.getText().toString());
        updateHeader();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putStringArrayList(STATE_SELECTED, new ArrayList<>(selected));
        outState.putString(STATE_QUERY,
                search == null || search.getText() == null ? "" : search.getText().toString());
    }

    private void loadChats() {
        all.clear();
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null || c.peer.isEmpty()) continue;
            if (c.type == ChatType.FAVORITES || ChatStore.isFavoritesPeer(c.peer)) continue;
            if (ChatStore.isEventsPeer(c.peer)) continue;
            all.add(c);
        }
    }

    private void applyFilter(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.getDefault());
        filtered.clear();
        for (Conversation c : all) {
            String title = c.title == null ? "" : c.title.toLowerCase(Locale.getDefault());
            String display = XmppManager.displayName(c.title == null || c.title.isEmpty() ? c.peer : c.title);
            if (q.isEmpty() || title.contains(q) || display.toLowerCase(Locale.getDefault()).contains(q)
                    || c.peer.toLowerCase(Locale.ROOT).contains(q)) {
                filtered.add(c);
            }
        }
        adapter.notifyDataSetChanged();
        if (filtered.isEmpty()) {
            empty.setText(all.isEmpty() ? R.string.community_no_chats : R.string.folder_chat_picker_empty);
            empty.setVisibility(View.VISIBLE);
            list.setVisibility(View.GONE);
        } else {
            empty.setVisibility(View.GONE);
            list.setVisibility(View.VISIBLE);
        }
    }

    private void updateHeader() {
        int n = selected.size();
        if (subtitle != null) {
            if (n > 0) {
                subtitle.setText(getString(R.string.folder_selected_count, n));
                subtitle.setVisibility(View.VISIBLE);
            } else {
                subtitle.setVisibility(View.GONE);
            }
        }
        saveButton.setText(n > 0
                ? getString(R.string.folder_chat_picker_save_n, n)
                : getString(R.string.folder_save));
        saveButton.setAlpha(n > 0 ? 1f : 0.6f);
    }

    private void save() {
        ArrayList<String> out = new ArrayList<>(selected);
        Intent data = new Intent();
        data.putStringArrayListExtra(EXTRA_RESULT, out);
        setResult(RESULT_OK, data);
        finish();
    }

    private String displayTitle(Conversation c) {
        String raw = c.title == null || c.title.isEmpty() ? c.peer : c.title;
        return XmppManager.displayName(raw);
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return filtered.size(); }
        @Override public Object getItem(int position) { return filtered.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) row = LayoutInflater.from(FolderChatPickerActivity.this)
                    .inflate(R.layout.item_pick_chat, parent, false);
            Conversation c = filtered.get(position);

            TextView avatar = row.findViewById(R.id.avatar);
            ImageView photo = row.findViewById(R.id.avatarPhoto);
            TextView title = row.findViewById(R.id.title);
            TextView preview = row.findViewById(R.id.preview);
            ImageView check = row.findViewById(R.id.check);

            String name = displayTitle(c);
            title.setText(name);

            boolean hasPhoto = AvatarStore.setImage(photo, FolderChatPickerActivity.this, c.peer);
            int sys = hasPhoto ? 0 : AvatarStore.systemBotAvatarRes(c.peer);
            if (hasPhoto) {
                photo.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else if (sys != 0) {
                photo.setImageResource(sys);
                photo.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else {
                photo.setVisibility(View.GONE);
                String letter = CommunityUi.monogram(name);
                avatar.setText(letter);
                avatar.setTextSize(letter.codePointCount(0, letter.length()) >= 2 ? 13f : 18f);
                avatar.setVisibility(View.VISIBLE);
            }

            String previewText = c.lastMessage == null ? ""
                    : RichText.toPlain(c.lastMessage).replace('\n', ' ').trim();
            preview.setText(previewText);
            preview.setVisibility(previewText.isEmpty() ? View.GONE : View.VISIBLE);

            boolean on = selected.contains(c.peer);
            check.setImageResource(on ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
            row.setContentDescription(on ? name + ", " + getString(R.string.group_member_selected) : name);
            return row;
        }
    }
}
