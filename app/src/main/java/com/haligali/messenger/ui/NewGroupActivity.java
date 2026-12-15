package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.util.DeletedChatsStore;
import com.haligali.messenger.util.Usernames;

import java.util.ArrayList;
import java.util.List;

/**
 * Second step of Telegram-style group creation: group name (+ optional public
 * link) for the members picked in {@link GroupMembersActivity}. Creates the
 * MUC room, invites every picked member, then opens the new group chat.
 */
public class NewGroupActivity extends AppCompatActivity {

    public static final String EXTRA_MEMBERS = "members";

    private EditText nameInput;
    private EditText usernameInput;
    private TextView membersSummary;
    private TextView createBtn;
    private ProgressBar progress;

    private final List<String> members = new ArrayList<>();
    private boolean creating;
    private boolean unameTouched;
    private boolean applyingSuggestion;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_new_group);

        ArrayList<String> picked = getIntent() == null ? null
                : getIntent().getStringArrayListExtra(EXTRA_MEMBERS);
        if (picked != null) members.addAll(picked);

        nameInput = findViewById(R.id.name);
        usernameInput = findViewById(R.id.username);
        membersSummary = findViewById(R.id.membersSummary);
        createBtn = findViewById(R.id.create);
        progress = findViewById(R.id.progress);

        membersSummary.setText(getString(R.string.group_members_summary, members.size()));

        findViewById(R.id.back).setOnClickListener(v -> finish());

        View avatarBox = findViewById(R.id.groupAvatar);
        if (avatarBox != null) {
            avatarBox.setOnClickListener(v -> Toast.makeText(
                    this, R.string.group_photo_soon, Toast.LENGTH_SHORT).show());
        }

        nameInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                updateCreateState();
                if (!unameTouched && usernameInput != null) {
                    applyingSuggestion = true;
                    usernameInput.setText(Usernames.suggestSlug(s == null ? "" : s.toString()));
                    usernameInput.setSelection(usernameInput.getText().length());
                    applyingSuggestion = false;
                }
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        usernameInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (!applyingSuggestion) unameTouched = true;
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        createBtn.setOnClickListener(v -> createGroup());
        updateCreateState();
        nameInput.requestFocus();
    }

    private void updateCreateState() {
        String name = nameInput.getText() == null ? "" : nameInput.getText().toString().trim();
        boolean ok = !creating && !name.isEmpty();
        createBtn.setEnabled(ok);
        createBtn.setAlpha(ok ? 1f : 0.4f);
    }

    private void createGroup() {
        if (creating) return;
        final String name = nameInput.getText() == null ? ""
                : nameInput.getText().toString().trim();
        if (name.isEmpty()) return;
        final String uname = Usernames.normalize(
                usernameInput.getText() == null ? "" : usernameInput.getText().toString());
        if (!uname.isEmpty() && !Usernames.isValid(uname)) {
            Toast.makeText(this, R.string.username_invalid, Toast.LENGTH_SHORT).show();
            return;
        }

        creating = true;
        updateCreateState();
        progress.setVisibility(View.VISIBLE);

        new Thread(() -> {
            XmppManager xm = XmppManager.get(this);
            if (!uname.isEmpty() && xm.usernameTaken(uname)) {
                runOnUiThread(() -> failCreate(getString(R.string.username_taken)));
                return;
            }
            String roomJid = xm.createGroup(name, uname.isEmpty() ? null : uname);
            final String createdRoom = roomJid;
            if (createdRoom != null && !createdRoom.isEmpty()) {
                // Open the chat first; invites go out right after on this
                // background thread. inviteToChannel waits for a server
                // reply, so with ~150 members sequential invites before
                // navigation would stall the new chat for seconds.
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    progress.setVisibility(View.GONE);
                    DeletedChatsStore.forget(this, createdRoom);
                    ChatStore.ensureThread(createdRoom, name, ChatType.GROUP);
                    ChatStore.setType(createdRoom, ChatType.GROUP);
                    setResult(RESULT_OK);
                    Toast.makeText(this, R.string.group_created, Toast.LENGTH_SHORT).show();
                    Intent i = new Intent(this, ChatKitChatActivity.class);
                    i.putExtra(ChatActivity.EXTRA_PEER, createdRoom);
                    i.putExtra(ChatActivity.EXTRA_TITLE, name);
                    startActivity(i);
                    finish();
                });
                for (String inv : members) {
                    try { xm.inviteToChannel(createdRoom, inv); } catch (Throwable ignored) {}
                }
                return;
            }
            runOnUiThread(() -> {
                if (isFinishing()) return;
                failCreate(getString(R.string.group_create_failed));
            });
        }, "create-group").start();
    }

    private void failCreate(String message) {
        if (isFinishing()) return;
        progress.setVisibility(View.GONE);
        creating = false;
        updateCreateState();
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
