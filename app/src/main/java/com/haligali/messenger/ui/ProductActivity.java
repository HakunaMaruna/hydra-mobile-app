package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.data.Cart;
import com.haligali.messenger.model.Product;

public class ProductActivity extends BaseActivity {

    public static final String EXTRA_PRODUCT_ID = "product_id";
    public static final String EXTRA_SHOP_JID = "shop_jid";

    private String shopJid;
    private Product product;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_product);
        com.haligali.messenger.util.IconPack.applyToActivity(this);

        shopJid = getIntent().getStringExtra(EXTRA_SHOP_JID);
        String pid = getIntent().getStringExtra(EXTRA_PRODUCT_ID);
        product = StorefrontActivity.findProduct(shopJid, pid);
        if (product == null) { finish(); return; }

        ((TextView) findViewById(R.id.emoji)).setText(product.imageEmoji);
        ((TextView) findViewById(R.id.title)).setText(product.title);
        ((TextView) findViewById(R.id.price)).setText(product.price);
        ((TextView) findViewById(R.id.stock)).setText(product.inStock ? getString(R.string.in_stock) : "");
        ((TextView) findViewById(R.id.desc)).setText(product.description);

        findViewById(R.id.back).setOnClickListener(v -> finish());

        Button addToCart = findViewById(R.id.addToCart);
        addToCart.setOnClickListener(v -> {
            Cart.add(product, shopJid);
            Toast.makeText(this, product.title + " → " + getString(R.string.cart_title), Toast.LENGTH_SHORT).show();
        });

        Button orderNow = findViewById(R.id.orderNow);
        orderNow.setOnClickListener(v -> {
            Cart.add(product, shopJid);
            startActivity(new Intent(this, CartActivity.class));
        });
    }
}
