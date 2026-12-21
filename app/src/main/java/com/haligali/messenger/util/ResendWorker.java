package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.haligali.messenger.XmppManager;

public class ResendWorker extends Worker {
    public static final String UNIQUE = "haligali-resend";

    public ResendWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull @Override
    public Result doWork() {
        try {
            XmppManager.get(getApplicationContext()).resendPendingNow();
            return Result.success();
        } catch (Throwable t) {
            DiagLog.w("RESEND", "resend work failed: " + t);
            return Result.retry();
        }
    }

    public static void enqueue(@Nullable Context ctx) {
        if (ctx == null) return;
        try {
            Constraints c = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
            OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(ResendWorker.class)
                    .setConstraints(c)
                    .build();
            WorkManager.getInstance(ctx.getApplicationContext())
                    .enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.REPLACE, req);
        } catch (Throwable t) {
            DiagLog.w("RESEND", "enqueue failed: " + t);
        }
    }
}
