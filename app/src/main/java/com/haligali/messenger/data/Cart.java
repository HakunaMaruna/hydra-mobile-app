package com.haligali.messenger.data;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.model.Product;
import java.util.ArrayList;
import java.util.List;

/** In-memory shopping cart for the demo storefront. */
public final class Cart {
    private static final List<Product> items = new ArrayList<>();
    private static String shopJid;

    private Cart() {}

    public static synchronized void add(@NonNull Product p, @NonNull String shopJid) {
        Cart.shopJid = shopJid;
        items.add(p);
    }

    public static synchronized void remove(@NonNull Product p) {
        items.remove(p);
    }

    public static synchronized void clear() {
        items.clear();
    }

    @NonNull public static synchronized List<Product> items() {
        return new ArrayList<>(items);
    }

    public static synchronized int count() {
        return items.size();
    }

    public static synchronized long totalMinor() {
        long t = 0;
        for (Product p : items) t += p.priceMinor;
        return t;
    }

    @NonNull public static synchronized String shopJid() {
        return shopJid;
    }

    @Nullable public static synchronized String currency() {
        if (items.isEmpty()) return "RUB";
        return items.get(0).currency != null ? items.get(0).currency : "RUB";
    }

    @NonNull public static String formatTotal() {
        long minor = totalMinor();
        return String.format("%,d.%02d %s", minor / 100, minor % 100, currency()).replace(',', ' ');
    }
}
