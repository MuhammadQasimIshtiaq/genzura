package com.gupzy.gupcut;

import android.app.Activity;
import android.content.ContentValues;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/** Saves the exported video to the gallery: Movies/Gupcut */
public class Saver {
    private final Activity app;
    private OutputStream out;
    private Uri uri;
    private File file;

    Saver(Activity a) { app = a; }

    @JavascriptInterface
    public synchronized boolean begin(String name, String type) {
        cancel();
        try {
            String ext = type != null && type.contains("webm") ? "webm" : "mp4";
            String fn = "gupcut_" + System.currentTimeMillis() + "." + ext;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.DISPLAY_NAME, fn);
                v.put(MediaStore.Video.Media.MIME_TYPE, "video/" + ext);
                v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Gupcut");
                v.put(MediaStore.Video.Media.IS_PENDING, 1);
                uri = app.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
                out = app.getContentResolver().openOutputStream(uri);
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Gupcut");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("Storage permission needed");
                file = new File(dir, fn);
                out = new FileOutputStream(file);
            }
            return true;
        } catch (Exception e) {
            fail(e);
            return false;
        }
    }

    @JavascriptInterface
    public synchronized boolean chunk(String base64) {
        if (out == null) return false;
        try {
            out.write(Base64.decode(base64, Base64.DEFAULT));
            return true;
        } catch (Exception e) {
            fail(e);
            return false;
        }
    }

    @JavascriptInterface
    public synchronized void finish() {
        if (out == null) return;
        try {
            out.close();
            out = null;
            if (uri != null) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                app.getContentResolver().update(uri, v, null, null);
            } else {
                MediaScannerConnection.scanFile(app, new String[]{file.getAbsolutePath()}, null, null);
            }
            uri = null;
            file = null;
            toast("Video saved in Gallery (Movies/Gupcut)");
        } catch (Exception e) {
            fail(e);
        }
    }

    /** Removes a half-written file */
    @JavascriptInterface
    public synchronized void cancel() {
        if (out == null && uri == null && file == null) return;
        try { if (out != null) out.close(); } catch (Exception ignored) { }
        try { if (uri != null) app.getContentResolver().delete(uri, null, null); } catch (Exception ignored) { }
        if (file != null) file.delete();
        out = null;
        uri = null;
        file = null;
    }

    private void fail(Exception e) {
        cancel();
        toast("Could not save video: " + e.getMessage());
    }

    private void toast(String t) {
        app.runOnUiThread(() -> Toast.makeText(app, t, Toast.LENGTH_LONG).show());
    }
}
