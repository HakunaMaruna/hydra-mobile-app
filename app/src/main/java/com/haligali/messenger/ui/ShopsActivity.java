package com.haligali.messenger.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ShopSampleData;
import com.haligali.messenger.data.ShopSorter;
import com.haligali.messenger.model.Shop;

import java.util.List;

/**
 * Multi-shop list. Looks like the chat list. Shops sorted by
 * relevance + reviews + rating ({@link ShopSorter}).
 *
 * <p>Multi-shop model + account/chat types (see {@link com.haligali.messenger.model.AccountType}
 * / {@link com.haligali.messenger.model.ChatType}): a regular user can create a
 * group chat, a channel, or a shop; a shop publishes a storefront. Storefront/
 * cart/order details are NOT built yet — this screen is the shop list entry.
 */
public class ShopsActivity extends BaseActivity {

    private ShopAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_shops);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        findViewById(R.id.createShop).setOnClickListener(v ->
                Toast.makeText(this, R.string.shops_create_soon, Toast.LENGTH_SHORT).show());

        ListView list = findViewById(R.id.list);
        adapter = new ShopAdapter(this);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Shop s = adapter.getItem(position);
            Intent i = new Intent(this, StorefrontActivity.class);
            i.putExtra(StorefrontActivity.EXTRA_SHOP_JID, s.jid);
            startActivity(i);
        });

        refresh();
        BottomIsland.attach(this, -1);
    }

    private void refresh() {
        List<Shop> shops = ShopSorter.sorted(ShopSampleData.demoShops());
        adapter.clear();
        adapter.addAll(shops);
        adapter.notifyDataSetChanged();
    }

    class ShopAdapter extends ArrayAdapter<Shop> {
        ShopAdapter(Context ctx) { super(ctx, 0); }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) convertView = LayoutInflater.from(getContext()).inflate(R.layout.item_shop, parent, false);
            Shop s = getItem(position);
            ((TextView) convertView.findViewById(R.id.emoji)).setText(s.emoji);
            ((TextView) convertView.findViewById(R.id.name)).setText(s.name);
            convertView.findViewById(R.id.verified).setVisibility(s.verified ? View.VISIBLE : View.GONE);
            ((TextView) convertView.findViewById(R.id.tagline)).setText(s.tagline);
            ((TextView) convertView.findViewById(R.id.rating)).setText(
                    getContext().getResources().getQuantityString(
                            R.plurals.shops_rating, s.reviewCount, s.rating, s.reviewCount, s.relevance));
            int unread = com.haligali.messenger.data.ChatStore.unreadCount(s.jid);
            TextView ub = convertView.findViewById(R.id.unreadBadge);
            if (ub != null) {
                if (unread > 0) { ub.setVisibility(View.VISIBLE); ub.setText(unread > 99 ? "99+" : String.valueOf(unread)); }
                else ub.setVisibility(View.GONE);
            }
            return convertView;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        BottomIsland.updateBadges(this);
    }
}
