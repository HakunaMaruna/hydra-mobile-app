package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.util.CommunityStore;

import java.util.ArrayList;
import java.util.List;

/** Communities: named groups of channels and chats, kept on this device. */
public class CommunitiesActivity extends AppCompatActivity {

    private final List<CommunityStore.Community> items = new ArrayList<>();
    private ListView list;
    private TextView empty;
    private CommunityAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_communities);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        ImageButton add = findViewById(R.id.addCommunity);
        if (add != null) add.setOnClickListener(v -> showCreateDialog());

        list = findViewById(R.id.communitiesList);
        empty = findViewById(R.id.communitiesEmpty);
        adapter = new CommunityAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= items.size()) return;
            CommunityStore.Community cm = items.get(position);
            startActivity(CommunityActivity.intent(this, cm.id));
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= items.size()) return true;
            confirmDelete(items.get(position));
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        items.clear();
        items.addAll(CommunityStore.list(this));
        adapter.notifyDataSetChanged();
        if (empty != null) empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showCreateDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_community_name, null, false);
        final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content)
                .create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        LinearLayout header = content.findViewById(R.id.communityHeader);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(header, dlg::dismiss);
        EditText name = content.findViewById(R.id.communityName);
        content.findViewById(R.id.communityCreate).setOnClickListener(v -> {
            String value = name == null ? "" : name.getText().toString().trim();
            if (value.isEmpty()) {
                Toast.makeText(this, R.string.community_name_hint, Toast.LENGTH_SHORT).show();
                return;
            }
            CommunityStore.Community cm = CommunityStore.create(this, value);
            dlg.dismiss();
            refresh();
            if (cm != null) startActivity(CommunityActivity.intent(this, cm.id));
        });
        dlg.show();
    }

    private void confirmDelete(CommunityStore.Community cm) {
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.community_delete)
                .setMessage(getString(R.string.community_delete_confirm, cm.name))
                .setPositiveButton(R.string.community_delete, (d, w) -> {
                    CommunityStore.delete(this, cm.id);
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private final class CommunityAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row = new LinearLayout(CommunitiesActivity.this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackgroundResource(R.drawable.bg_card);
            int p = dp(14);
            row.setPadding(p, p, p, p);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            lp.leftMargin = dp(8);
            lp.rightMargin = dp(8);
            row.setLayoutParams(lp);

            CommunityStore.Community cm = items.get(position);
            TextView title = new TextView(CommunitiesActivity.this);
            title.setText(cm.name);
            title.setTextColor(getResources().getColor(R.color.text_primary));
            title.setTextSize(16f);
            title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
            row.addView(title);

            TextView count = new TextView(CommunitiesActivity.this);
            count.setText(getString(R.string.community_count, cm.peers.size()));
            count.setTextColor(getResources().getColor(R.color.text_secondary));
            count.setTextSize(13f);
            count.setPadding(0, dp(2), 0, 0);
            row.addView(count);
            return row;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
