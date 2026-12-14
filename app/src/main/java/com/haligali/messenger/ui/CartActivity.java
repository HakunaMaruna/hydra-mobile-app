package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.Cart;
import com.haligali.messenger.data.ShopSampleData;
import com.haligali.messenger.model.Product;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

public class CartActivity extends AppCompatActivity {

    private CartAdapter adapter;
    private TextView total, empty;
    private ListView items;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_cart);
        com.haligali.messenger.util.IconPack.applyToActivity(this);

        items = findViewById(R.id.items);
        total = findViewById(R.id.total);
        empty = findViewById(R.id.empty);
        adapter = new CartAdapter(this);
        items.setAdapter(adapter);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        findViewById(R.id.checkout).setOnClickListener(v -> checkout());
        refresh();
    }

    private void refresh() {
        List<Product> list = Cart.items();
        adapter.clear();
        adapter.addAll(list);
        adapter.notifyDataSetChanged();
        total.setText(Cart.formatTotal());
        empty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void checkout() {
        if (Cart.count() == 0) { toast(getString(R.string.cart_empty)); return; }
        String shopJid = Cart.shopJid();
        if (shopJid == null || shopJid.isEmpty()) shopJid = ShopSampleData.DEMO_SHOP_JID;

        try {
            JSONObject order = new JSONObject();
            order.put("type", "hydra.order");
            order.put("shop", shopJid);
            order.put("totalMinor", Cart.totalMinor());
            order.put("currency", Cart.currency());
            JSONArray arr = new JSONArray();
            for (Product p : Cart.items()) {
                JSONObject o = new JSONObject();
                o.put("id", p.id);
                o.put("title", p.title);
                o.put("priceMinor", p.priceMinor);
                arr.put(o);
            }
            order.put("items", arr);

            XmppManager xmpp = XmppManager.get(this);
            boolean ok = xmpp.sendOrder(shopJid, order.toString());
            // represent order in chat thread too
            com.haligali.messenger.data.ChatStore.ensureThread(shopJid, ShopSampleData.DEMO_SHOP_NAME);
            toast(getString(R.string.order_sent));
            Cart.clear();
            // open chat with shop
            android.content.Intent i = new android.content.Intent(this, ChatActivity.class);
            i.putExtra(ChatActivity.EXTRA_PEER, shopJid);
            i.putExtra(ChatActivity.EXTRA_TITLE, ShopSampleData.DEMO_SHOP_NAME);
            startActivity(i);
            refresh();
        } catch (Exception e) {
            toast(getString(R.string.err_checkout, String.valueOf(e.getMessage())));
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    class CartAdapter extends ArrayAdapter<Product> {
        CartAdapter(Context ctx) { super(ctx, 0); }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) convertView = LayoutInflater.from(getContext()).inflate(R.layout.item_cart, parent, false);
            final Product p = getItem(position);
            ((android.widget.TextView) convertView.findViewById(R.id.emoji)).setText(p.imageEmoji);
            ((android.widget.TextView) convertView.findViewById(R.id.title)).setText(p.title);
            ((android.widget.TextView) convertView.findViewById(R.id.price)).setText(p.price);
            convertView.findViewById(R.id.remove).setOnClickListener(v -> { Cart.remove(p); refresh(); });
            return convertView;
        }
    }
}
