package com.haligali.messenger.ui;

import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.BlockedStore;
import com.haligali.messenger.util.Usernames;

import java.util.ArrayList;
import java.util.List;

/**
 * Blocked users (XEP-0191 server list, ejabberd mod_blocking). Renders the
 * local cache immediately, refreshes it from the server in the background,
 * and unblocks through XmppManager (server IQ + optimistic cache update).
 */
public class BlockedUsersActivity extends AppCompatActivity {

    private List<String> items = new ArrayList<>();
    private BlockAdapter adapter;
    private TextView emptyView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_blocked_users);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.blockedEmpty);

        ListView list = findViewById(R.id.blockedList);
        adapter = new BlockAdapter();
        list.setAdapter(adapter);
        rerender();

        XmppManager.get(this).refreshBlockList();
        // One delayed re-render picks up the async server sync.
        list.postDelayed(this::rerender, 1500);
    }

    @Override protected void onResume() {
        super.onResume();
        rerender();
    }

    private void rerender() {
        items = BlockedStore.list(this);
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private final class BlockAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_blocked_user, parent, false);
            }
            final String jid = items.get(position);
            TextView name = v.findViewById(R.id.blockedName);
            String at = Usernames.atName(jid);
            name.setText(at.isEmpty() ? jid : at);
            View unblock = v.findViewById(R.id.unblockButton);
            unblock.setOnClickListener(clicked -> {
                XmppManager.get(BlockedUsersActivity.this).unblockContact(jid);
                Toast.makeText(BlockedUsersActivity.this, R.string.user_unblocked_toast, Toast.LENGTH_SHORT).show();
                rerender();
            });
            return v;
        }
    }
}
