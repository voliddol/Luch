package com.local.tvlauncher;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The user's own background picture. It is copied, scaled to the screen, into device-protected
 * storage, so the home screen can show it even before the user is unlocked.
 */
final class Wallpaper {
    static final String[] MODES = {"Чёрный", "Свечение цвета темы", "Размытый баннер приложения", "Своя картинка",
            "Луч проектора (анимация)", "Огни зала (анимация)", "Видео с устройства"};
    static final int BLACK = 0;
    static final int GLOW = 1;
    static final int BANNER = 2;
    static final int IMAGE = 3;
    static final int BEAM = 4;
    static final int BOKEH = 5;
    static final int VIDEO = 6;

    /** Modes whose picture changes on screen; only the shades are baked for them. */
    static boolean live(int mode) {
        return mode == BANNER || mode == BEAM || mode == BOKEH || mode == VIDEO;
    }

    private static final String[] EXT = {".jpg", ".jpeg", ".png", ".webp"};

    private Wallpaper() {
    }

    static File file(Context c) {
        return new File(c.createDeviceProtectedStorageContext().getFilesDir(), "wallpaper.jpg");
    }

    /** The legacy four directories remain the default after an upgrade. A chosen album
     * shows just its own photos. Unmounted or revoked albums fall back to the clock. */
    static List<Uri> slides(Context c, String album, CancellationSignal signal) {
        List<Uri> out = new ArrayList<>();
        try {
            if (album.isEmpty()) {
                File root = Environment.getExternalStorageDirectory();
                for (String dir : new String[]{"Download", "Pictures", "DCIM", "Movies"}) {
                    collect(new File(root, dir), out, 2, signal);
                }
            } else {
                Uri uri = Uri.parse(album);
                if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                    collect(new File(uri.getPath()), out, 0, signal);
                } else {
                    String id = DocumentsContract.getTreeDocumentId(uri);
                    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, id);
                    String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE,
                            Document.COLUMN_DISPLAY_NAME};
                    try (Cursor rows = c.getContentResolver().query(children, columns, null, null, null, signal)) {
                        while (rows != null && rows.moveToNext()) {
                            signal.throwIfCanceled();
                            String mime = rows.getString(1);
                            if (!Document.MIME_TYPE_DIR.equals(mime) && ((mime != null && mime.startsWith("image/"))
                                    || isPicture(rows.getString(2)))) {
                                out.add(DocumentsContract.buildDocumentUriUsingTree(uri, rows.getString(0)));
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException unavailable) {
            out.clear();
        }
        return out;
    }

    /** After a decode failure, distinguish a damaged photo from an unplugged album. */
    static boolean albumAvailable(Context c, String album, CancellationSignal signal) {
        if (album.isEmpty()) return true;
        Uri uri = Uri.parse(album);
        try {
            signal.throwIfCanceled();
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                File dir = new File(uri.getPath());
                return dir.isDirectory() && dir.canRead();
            }
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
            try (Cursor rows = c.getContentResolver().query(doc, new String[]{Document.COLUMN_MIME_TYPE},
                    null, null, null, signal)) {
                return rows != null && rows.moveToFirst() && Document.MIME_TYPE_DIR.equals(rows.getString(0));
            }
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean isPicture(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String e : EXT) if (lower.endsWith(e)) return true;
        return false;
    }

    private static void collect(File dir, List<Uri> out, int depth, CancellationSignal signal) {
        signal.throwIfCanceled();
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            signal.throwIfCanceled();
            if (f.isDirectory()) {
                if (depth > 0 && !f.getName().startsWith(".")) collect(f, out, depth - 1, signal);
                continue;
            }
            if (!f.isHidden() && isPicture(f.getName())) out.add(Uri.fromFile(f));
        }
    }

    /**
     * Decodes {@code src} cropped and scaled to fit the screen without upscaling small pictures,
     * or returns null if the picture cannot be read.
     * A 4000x3000 photo becomes 1920x1080 (8 MB) instead of 2000x1500 (12 MB).
     */
    static Bitmap decodeForScreen(Context c, Uri src, CancellationSignal signal) {
        int sw = Math.max(1, c.getResources().getDisplayMetrics().widthPixels);
        int sh = Math.max(1, c.getResources().getDisplayMetrics().heightPixels);
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try {
            decode(c, src, o, signal, null);
        } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
            return null;
        }
        int width = o.outWidth, height = o.outHeight;
        if (width <= 0 || height <= 0) return null;
        int sample = screenSample(width, height, sw, sh);
        int safeSample = boundedSample(width, height, sw, sh, sample);
        o = new BitmapFactory.Options();
        if (safeSample != sample) {
            // An extreme aspect ratio can make the full bitmap huge even after subsampling.
            // Decode only the visible centre if the image format supports region decoding.
            float scale = fillScale(width, height, sw, sh);
            int cw = cropSize(width, sw, scale), ch = cropSize(height, sh, scale);
            int x = (width - cw) / 2, y = (height - ch) / 2;
            o.inSampleSize = sample;
            try {
                Bitmap cropped = decode(c, src, o, signal, new Rect(x, y, x + cw, y + ch));
                if (cropped != null) return fitScreen(cropped, sw, sh);
            } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
                // Try a bounded full decode for formats without a usable region decoder.
            }
        }
        o.inSampleSize = safeSample;
        try {
            Bitmap b = decode(c, src, o, signal, null);
            return b == null ? null : fitScreen(b, sw, sh);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    static int screenSample(int width, int height, int sw, int sh) {
        int sample = 1;
        while (width / (sample * 2L) >= sw && height / (sample * 2L) >= sh) sample *= 2;
        return sample;
    }

    static int boundedSample(int width, int height, int sw, int sh, int sample) {
        while (width > 2L * sw * sample || height > 2L * sh * sample) sample *= 2;
        return sample;
    }

    private static Bitmap decode(Context c, Uri src, BitmapFactory.Options options, CancellationSignal signal,
                                 Rect region) throws IOException {
        if (signal != null) signal.throwIfCanceled();
        try (AssetFileDescriptor data = c.getContentResolver().openAssetFileDescriptor(src, "r", signal)) {
            if (data == null) return null;
            try (InputStream in = data.createInputStream()) {
                if (region == null) return BitmapFactory.decodeStream(in, null, options);
                BitmapRegionDecoder decoder = BitmapRegionDecoder.newInstance(in, false);
                if (decoder == null) return null;
                try {
                    return decoder.decodeRegion(region, options);
                } finally {
                    decoder.recycle();
                }
            }
        }
    }

    /** Centre-crops to the screen's shape and scales down to the screen size. Recycles {@code b}. */
    private static Bitmap fitScreen(Bitmap b, int sw, int sh) {
        int width = b.getWidth(), height = b.getHeight();
        if (width <= sw && height <= sh) return b;
        float scale = fillScale(width, height, sw, sh);
        int cw = cropSize(width, sw, scale), ch = cropSize(height, sh, scale);
        Bitmap out = null;
        try {
            Matrix m = new Matrix();
            float downscale = Math.min(1f, scale);
            m.setScale(downscale, downscale);
            out = Bitmap.createBitmap(b, (width - cw) / 2, (height - ch) / 2, cw, ch, m, true);
            return out;
        } finally {
            if (out != b) b.recycle();
        }
    }

    private static float fillScale(int width, int height, int sw, int sh) {
        return Math.max(sw / (float) width, sh / (float) height);
    }

    static int cropSize(int source, int viewport, float scale) {
        return Math.max(1, Math.min(source, Math.round(viewport / scale)));
    }

    /** Decodes {@code src} scaled down to about the screen size and stores it as the wallpaper. */
    static File prepare(Context c, Uri src, CancellationSignal signal) throws IOException {
        Bitmap b = decodeForScreen(c, src, signal);
        if (b == null) throw new IOException("Unreadable image");
        File tmp = null;
        try {
            signal.throwIfCanceled();
            tmp = File.createTempFile("wallpaper-", ".tmp", file(c).getParentFile());
            try (OutputStream out = new FileOutputStream(tmp)) {
                if (!b.compress(Bitmap.CompressFormat.JPEG, 90, out)) throw new IOException("Image write failed");
            }
            return tmp;
        } catch (IOException | RuntimeException error) {
            if (tmp != null) tmp.delete();
            throw error;
        } finally {
            b.recycle();
        }
    }

    /**
     * The stored wallpaper, or null. Full 8-bit colour: 565 would band in the dark gradients.
     * Also fitted to the screen, for a picture stored by an older version at a larger size.
     */
    static Bitmap load(Context c) {
        File f = file(c);
        return f.exists() ? decodeForScreen(c, Uri.fromFile(f), null) : null;
    }
}
