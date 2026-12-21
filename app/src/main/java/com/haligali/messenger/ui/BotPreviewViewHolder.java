package com.haligali.messenger.ui;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.BotPreviewLoader;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.EntityLinks;
import com.haligali.messenger.util.Usernames;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Renders bot-specific preview metadata (description, commands, tags) fetched
 * from the public API, extracted from {@link MessageAdapter#bindEntityPreview}
 * as part of remediation {@code 2.1.2.b}.
 * <p>
 * The general entity card (avatar, title, base description, click) stays in
 * {@link MessageAdapter}; this holder only owns the async bot-metadata fetch
 * and the rich description appended under the entity title.
 */
public class BotPreviewViewHolder extends RecyclerView.ViewHolder {
    public final TextView entityDesc;

    /** Position of the item currently being bound; used to drop stale callbacks. */
    private int bindPosition = RecyclerView.NO_POSITION;

    public BotPreviewViewHolder(@NonNull View itemView) {
        super(itemView);
        entityDesc = itemView.findViewById(R.id.entityDesc);
    }

    /**
     * If {@code ent} is a bot, asynchronously load its metadata and render the
     * rich description under the entity title. Returns {@code true} when a bot
     * preview was started, {@code false} when {@code ent} is not a bot.
     *
     * @param position adapter position of the bound item, compared against
     *                 in-flight callbacks to avoid writing to a recycled view.
     */
    public boolean bindBotMetadata(@NonNull Context ctx, @NonNull Msg m, @NonNull EntityLinks.Entity ent, int position) {
        if (!isBot(ent)) return false;
        bindPosition = position;

        String botName = ent.name == null ? "" : ent.name;
        String ownLocalpart = ownLocalpart(ctx);

        // Fail-closed: show rich preview only for members of private bots or any public bot.
        BotPreviewLoader.load(ctx, ownLocalpart, botName, preview -> {
            if (preview == null) return;
            boolean isPublic;
            String owner;
            try {
                isPublic = preview.optBoolean("public", false);
                owner = preview.optString("owner", "");
            } catch (Throwable t) {
                // Any doubt about the record hides the preview: a private
                // bot's card must never leak because parsing broke.
                DiagLog.w("BOT", "bot record unreadable, preview hidden bot=" + botName + ": " + t);
                return;
            }
            if (!isPublic && !ownLocalpart.equalsIgnoreCase(owner)) {
                return; // not authorized to see rich preview of a private bot
            }
            itemView.post(() -> {
                if (bindPosition != position) return;
                try {
                    String descLine = null;
                    String description = preview.optString("description", "").trim();
                    if (description != null && !description.isEmpty()) descLine = description;
                    else {
                        String about = preview.optString("about", "").trim();
                        if (about != null && !about.isEmpty()) descLine = about;
                    }
                    JSONArray commands = preview.optJSONArray("commands");
                    String commandsLine = null;
                    if (commands != null && commands.length() > 0) {
                        StringBuilder sb = new StringBuilder();
                        int max = Math.min(commands.length(), 4);
                        for (int i = 0; i < max; i++) {
                            if (i > 0) sb.append(" · ");
                            Object cmd = commands.opt(i);
                            if (cmd instanceof JSONObject) {
                                String cname = ((JSONObject) cmd).optString("command", "").trim();
                                String cdesc = ((JSONObject) cmd).optString("description", "").trim();
                                if (!cname.isEmpty()) sb.append("/").append(cname);
                                if (!cdesc.isEmpty() && sb.length() < 60)
                                    sb.append(" — ").append(cdesc);
                            } else if (cmd instanceof String) {
                                sb.append("/").append(((String) cmd).trim());
                            }
                        }
                        if (sb.length() > 0) commandsLine = sb.toString();
                    }
                    StringBuilder finalDesc = new StringBuilder();
                    finalDesc.append(descLine == null ? "" : descLine);
                    if (commandsLine != null && commandsLine.length() > 0) {
                        if (finalDesc.length() > 0) finalDesc.append("\n");
                        finalDesc.append(commandsLine);
                    }
                    JSONArray tags = preview.optJSONArray("tags");
                    if (tags != null && tags.length() > 0) {
                        if (finalDesc.length() > 0) finalDesc.append("\n");
                        for (int i = 0; i < tags.length(); i++) {
                            if (i > 0) finalDesc.append(" ");
                            finalDesc.append("#").append(tags.optString(i, "").trim());
                        }
                    }
                    if (finalDesc.length() > 0 && entityDesc != null) {
                        entityDesc.setText(finalDesc.toString());
                        entityDesc.setVisibility(View.VISIBLE);
                    }
                } catch (Throwable t) {
                    // Card rendering is cosmetic: a broken field must not crash
                    // the list, but it should be traceable.
                    DiagLog.w("BOT", "bot preview render failed: " + t);
                }
            });
        });
        return true;
    }

    private static boolean isBot(EntityLinks.Entity ent) {
        return "b".equals(ent.section)
                || (ent.jid != null && Usernames.isBot(ent.jid));
    }

    private static String ownLocalpart(Context ctx) {
        try {
            String lp = com.haligali.messenger.XmppManager.get(ctx).ownLocalpart();
            return lp != null ? lp : "";
        } catch (Throwable t) {
            DiagLog.w("BOT", "own localpart unavailable, bot preview restricted: " + t);
            return "";
        }
    }
}
