package com.haligali.messenger.data;

import androidx.annotation.NonNull;

import com.haligali.messenger.model.Product;
import com.haligali.messenger.model.Shop;
import java.util.ArrayList;
import java.util.List;

/** Built-in demo storefront(s) so the shop feature is usable without any backend. */
public final class ShopSampleData {

    public static final String DEMO_SHOP_JID = "shop@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN;
    public static final String DEMO_SHOP_NAME = "Hydra Маркет";

    @NonNull public static List<Shop> demoShops() {
        List<Shop> shops = new ArrayList<>();
        shops.add(demoShop("shop.fashion@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN, "StyleShop", "Одежда и обувь", "👗", "fashion", 4.6, 1240, 0.92, true));
        shops.add(demoShop("shop.tech@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN, "TechMart", "Гаджеты и электроника", "📱", "tech", 4.4, 3120, 0.88, true));
        shops.add(demoShop("shop.books@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN, "BookNest", "Книги и канцелярия", "📚", "books", 4.8, 540, 0.75, false));
        shops.add(demoShop("shop.food@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN, "FoodBox", "Еда и доставка", "🍔", "food", 4.2, 2100, 0.81, true));
        return ShopSorter.sorted(shops);
    }

    private static Shop demoShop(String jid, String name, String tagline, String emoji, String cat,
                                 double rating, int reviews, double relevance, boolean verified) {
        Shop s = new Shop(jid, name, tagline, emoji);
        s.rating = rating; s.reviewCount = reviews; s.relevance = relevance; s.category = cat; s.verified = verified;
        return s;
    }

    @NonNull public static Shop haliGaliMarket() {
        Shop shop = new Shop(DEMO_SHOP_JID, DEMO_SHOP_NAME,
                "Товары прямо в мессенджере. Заказы шлются по XMPP с шифрованием.", "🛍️");
        shop.products.add(new Product("p1", "Сумка-мессенджер", "Водонепроницаемая, 12 л, для ноутбука до 15″.",
                "2 490 ₽", 249000, "RUB", "🎒", true));
        shop.products.add(new Product("p2", "Умная колонка", "Голосовой помощник, Wi-Fi, Bluetooth, 12 Вт.",
                "4 990 ₽", 499000, "RUB", "🔊", true));
        shop.products.add(new Product("p3", "Беспроводные наушники", "Шумоподавление, 30 ч автономной работы.",
                "5 990 ₽", 599000, "RUB", "🎧", true));
        shop.products.add(new Product("p4", "Чехол для телефона", "Прозрачный, ударопрочный, беспроводная зарядка.",
                "990 ₽", 99000, "RUB", "📱", true));
        shop.products.add(new Product("p5", "Пауэрбанк 10000 мА·ч", "Два USB, быстрая зарядка, Type-C.",
                "1 990 ₽", 199000, "RUB", "🔋", true));
        shop.products.add(new Product("p6", "Подарочная карта", "Электронный код на любую сумму.",
                "1 000 ₽", 100000, "RUB", "🎁", true));
        shop.rating = 4.5; shop.reviewCount = 860; shop.relevance = 1.0; shop.verified = true; shop.category = "market";
        return shop;
    }

    @NonNull public static Shop shopByJid(@NonNull String jid) {
        for (Shop s : demoShops()) {
            if (s.jid.equalsIgnoreCase(jid)) return s;
        }
        // any contact that looks like a shop
        Shop s = new Shop(jid, jid, "Магазин в мессенджере", "🏬");
        return s;
    }
}
