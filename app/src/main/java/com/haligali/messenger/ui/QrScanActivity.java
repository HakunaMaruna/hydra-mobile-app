package com.haligali.messenger.ui;

import android.Manifest;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ImageButton;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.haligali.messenger.R;
import com.haligali.messenger.util.DiagLog;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** QR scanner (CameraX preview + ZXing decode). Result is routed through ChatsActivity deep links. */
public class QrScanActivity extends BaseActivity {
    private static final int REQ_CAMERA = 71;

    private PreviewView previewView;
    private Camera camera;
    private boolean torchOn;
    private boolean handled;
    private ExecutorService analysisExecutor;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_qr_scan);
        previewView = findViewById(R.id.scanPreview);
        analysisExecutor = Executors.newSingleThreadExecutor();
        findViewById(R.id.scanClose).setOnClickListener(v -> finish());
        ImageButton torch = findViewById(R.id.scanTorch);
        torch.setOnClickListener(v -> {
            if (camera == null) return;
            torchOn = !torchOn;
            try { camera.getCameraControl().enableTorch(torchOn); } catch (Throwable ignored) {}
            torch.setAlpha(torchOn ? 1f : 0.55f);
        });
        torch.setAlpha(0.55f);
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            bindCamera();
        } else {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            bindCamera();
        } else {
            Toast.makeText(this, R.string.qr_scan_denied, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void bindCamera() {
        ListenableFuture<ProcessCameraProvider> providerFuture = ProcessCameraProvider.getInstance(this);
        providerFuture.addListener(() -> {
            try {
                ProcessCameraProvider provider = providerFuture.get();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                analysis.setAnalyzer(analysisExecutor, this::decodeFrame);
                provider.unbindAll();
                camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
            } catch (Throwable t) {
                DiagLog.e("QRSCAN", "bind failed: " + t);
                Toast.makeText(this, R.string.qr_scan_denied, Toast.LENGTH_LONG).show();
                finish();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void decodeFrame(ImageProxy image) {
        try {
            if (handled) return;
            ImageProxy.PlaneProxy plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            int w = image.getWidth();
            int h = image.getHeight();
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result result = new QRCodeReader().decode(bitmap);
            String text = result.getText();
            if (text != null && !text.trim().isEmpty()) {
                handled = true;
                String scanned = text.trim();
                runOnUiThread(() -> openScanned(scanned));
            }
        } catch (Throwable ignored) {
            // No QR in this frame — keep scanning.
        } finally {
            image.close();
        }
    }

    private void openScanned(String text) {
        try {
            Uri uri = Uri.parse(text);
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.setComponent(new ComponentName(this, ChatsActivity.class));
            i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Throwable t) {
            DiagLog.w("QRSCAN", "open failed: " + t);
            Toast.makeText(this, text, Toast.LENGTH_LONG).show();
        }
        finish();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (analysisExecutor != null) analysisExecutor.shutdownNow();
    }
}
