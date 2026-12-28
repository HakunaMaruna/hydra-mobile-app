package com.haligali.messenger.db;

import androidx.annotation.NonNull;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

@Database(entities = {MessageEntity.class, ConversationEntity.class}, version = 9, exportSchema = false)
public abstract class AppDatabase extends RoomDatabase {
    /** v1 -> v2: add media attachment columns (voice/photo/video/file). */
    static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaUrl TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaKey TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN mime TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN fileName TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN durationMs INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE messages ADD COLUMN waveform TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaLocalPath TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaKind TEXT");
        }
    };
    /** v2 -> v3: channel post metadata (author, silent, expiresAt). */
    static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN author TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN silent INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE messages ADD COLUMN expiresAt INTEGER NOT NULL DEFAULT 0");
        }
    };
    /** v3 -> v4: album media urls/keys. */
    static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN albumUrls TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN albumKeys TEXT");
        }
    };
    /** v4 -> v5: synced reactions + repost counters. */
    static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN reactionUsers TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN repostUsers TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN myReaction TEXT");
        }
    };
    /** v5 -> v6: quoted comment inside a channel thread (reply within comments). */
    static final Migration MIGRATION_5_6 = new Migration(5, 6) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN quoteToId TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN quotePreview TEXT");
        }
    };
    /** v6 -> v7: media dimensions for aspect-correct video/photo bubbles. */
    static final Migration MIGRATION_6_7 = new Migration(6, 7) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaWidth INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE messages ADD COLUMN mediaHeight INTEGER NOT NULL DEFAULT 0");
        }
    };
    /** v7 -> v8: per-conversation mention counter (additive; legacy mention flag kept). */
    static final Migration MIGRATION_7_8 = new Migration(7, 8) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN mentionCount INTEGER NOT NULL DEFAULT 0");
        }
    };
    /** v8 -> v9: local cached paths for album media items. */
    static final Migration MIGRATION_8_9 = new Migration(8, 9) {
        @Override public void migrate(SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN albumLocals TEXT");
        }
    };
    private static volatile AppDatabase INSTANCE;

    public abstract MessageDao messages();
    public abstract ConversationDao conversations();

    @NonNull public static AppDatabase get(@NonNull Context ctx) {
        if (INSTANCE == null) {
            synchronized (AppDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(ctx.getApplicationContext(), AppDatabase.class, "haligali.db")
                            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
                            // No fallbackToDestructiveMigration(): a missing migration
                            // must fail loudly instead of silently wiping local chat
                            // history on an app update. No allowMainThreadQueries():
                            // every Room call in ChatStore is routed off the main
                            // thread (remediation 2.4.1).
                            .build();
                }
            }
        }
        return INSTANCE;
    }

    /** Close and forget the singleton so its files can be safely wiped on logout. */
    public static void reset() {
        synchronized (AppDatabase.class) {
            if (INSTANCE != null) {
                try { INSTANCE.close(); } catch (Exception ignored) {}
                INSTANCE = null;
            }
        }
    }
}
