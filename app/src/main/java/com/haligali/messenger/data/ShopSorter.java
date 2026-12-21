package com.haligali.messenger.data;

import androidx.annotation.NonNull;

import com.haligali.messenger.model.Shop;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Sort shops for the multi-shop list: <b>relevance + reviews + rating</b>.
 * Combined score; verified breaks ties. (Server-side ranking in production.)
 */
public final class ShopSorter {

    private ShopSorter() {}

    /** Weighted score. */
    public static double score(@NonNull Shop s) {
        double rating = s.rating / 5.0;                         // 0..1
        double reviews = Math.log1p(Math.max(0, s.reviewCount)) / Math.log1p(5000); // 0..~1
        double relevance = clamp(s.relevance);
        // relevance first, then reviews volume, then rating; verified bonus
        return relevance * 0.45 + reviews * 0.25 + rating * 0.30 + (s.verified ? 0.05 : 0.0);
    }

    @NonNull public static List<Shop> sorted(@NonNull List<Shop> in) {
        List<Shop> out = new ArrayList<>(in);
        Collections.sort(out, new Comparator<Shop>() {
            @Override public int compare(Shop a, Shop b) {
                int c = Double.compare(score(b), score(a)); // desc
                if (c != 0) return c;
                c = Double.compare(b.relevance, a.relevance);
                if (c != 0) return c;
                c = Integer.compare(b.reviewCount, a.reviewCount);
                if (c != 0) return c;
                return Double.compare(b.rating, a.rating);
            }
        });
        return out;
    }

    private static double clamp(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }
}
