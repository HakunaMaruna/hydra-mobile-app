package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.data.Cart;
import com.haligali.messenger.data.ShopSampleData;
import com.haligali.messenger.model.Product;
import com.haligali.messenger.model.Shop;

import java.util.Locale;

public class StorefrontActivity extends BaseActivity {

    public static final String EXTRA_SHOP_JID = "shop_jid";

    private Shop shop;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_storefront);
        com.haligali.messenger.util.IconPack.applyToActivity(this);

        String jid = getIntent().getStringExtra(EXTRA_SHOP_JID);
        shop = ShopSampleData.shopByJid(jid != null ? jid : ShopSampleData.DEMO_SHOP_JID);

        ((TextView) findViewById(R.id.shopName)).setText(shop.name);
        ((TextView) findViewById(R.id.shopTagline)).setText(shop.tagline);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        findViewById(R.id.cart).setOnClickListener(v -> openCart());
        findViewById(R.id.openCart2).setOnClickListener(v -> openCart());
        findViewById(R.id.chatWithShop).setOnClickListener(v -> {
            Intent i = new Intent(this, ChatActivity.class);
            i.putExtra(ChatActivity.EXTRA_PEER, shop.jid);
            i.putExtra(ChatActivity.EXTRA_TITLE, shop.name);
            startActivity(i);
        });

        ListView products = findViewById(R.id.products);
        final ProductAdapter adapter = new ProductAdapter(this);
        adapter.addAll(shop.products);
        products.setAdapter(adapter);
        products.setOnItemClickListener((parent, view, position, id) -> {
            Product p = adapter.getItem(position);
            Intent i = new Intent(this, ProductActivity.class);
            i.putExtra(ProductActivity.EXTRA_PRODUCT_ID, p.id);
            i.putExtra(ProductActivity.EXTRA_SHOP_JID, shop.jid);
            startActivity(i);
        });
    }

    private void openCart() { startActivity(new Intent(this, CartActivity.class)); }

    class ProductAdapter extends ArrayAdapter<Product> {
        ProductAdapter(Context ctx) { super(ctx, 0); }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) convertView = LayoutInflater.from(getContext()).inflate(R.layout.item_product, parent, false);
            Product p = getItem(position);
            ((TextView) convertView.findViewById(R.id.emoji)).setText(p.imageEmoji);
            ((TextView) convertView.findViewById(R.id.title)).setText(p.title);
            ((TextView) convertView.findViewById(R.id.price)).setText(p.price);
            ((TextView) convertView.findViewById(R.id.stock)).setText(p.inStock ? getString(R.string.in_stock) : "");
            return convertView;
        }
    }

    static Product findProduct(String shopJid, String id) {
        Shop s = ShopSampleData.shopByJid(shopJid);
        for (Product p : s.products) if (p.id.equals(id)) return p;
        return null;
    }
}
