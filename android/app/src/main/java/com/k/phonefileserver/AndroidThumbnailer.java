package com.k.phonefileserver;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;

import com.k.phonefileserver.server.FileApi;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.Semaphore;

/** Builds small JPEG thumbnails for images and videos and caches them on disk. */
public final class AndroidThumbnailer implements FileApi.Thumbnailer {

    private final File dir;
    /** Decoding is memory-heavy; never run more than two at a time. */
    private final Semaphore gate = new Semaphore(2);

    public AndroidThumbnailer(File cacheDir) {
        this.dir = new File(cacheDir, "thumbs");
        //noinspection ResultOfMethodCallIgnored
        this.dir.mkdirs();
    }

    @Override
    public File thumb(File src, int size) throws IOException {
        File out = new File(dir, key(src, size) + ".jpg");
        if (out.isFile() && out.length() > 0) return out;

        gate.acquireUninterruptibly();
        try {
            if (out.isFile() && out.length() > 0) return out;
            String name = src.getName().toLowerCase(Locale.ROOT);
            Bitmap bmp = isVideo(name) ? videoFrame(src, size) : image(src, size);
            if (bmp == null) return null;
            File tmp = new File(dir, out.getName() + "." + Thread.currentThread().getId() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 80, fos);
            } finally {
                bmp.recycle();
            }
            if (!tmp.renameTo(out)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return out.isFile() ? out : null;
            }
            return out;
        } finally {
            gate.release();
        }
    }

    private static boolean isVideo(String lowerName) {
        return lowerName.endsWith(".mp4") || lowerName.endsWith(".m4v") || lowerName.endsWith(".mkv")
                || lowerName.endsWith(".webm") || lowerName.endsWith(".mov") || lowerName.endsWith(".3gp")
                || lowerName.endsWith(".avi");
    }

    private static Bitmap image(File src, int size) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(src.getPath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        int longest = Math.max(bounds.outWidth, bounds.outHeight);
        while (longest / (sample * 2) >= size) sample *= 2;

        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap decoded = BitmapFactory.decodeFile(src.getPath(), opts);
        if (decoded == null) return null;
        return fit(rotate(decoded, exifOrientation(src)), size);
    }

    private static Bitmap videoFrame(File src, int size) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(src.getPath());
            Bitmap frame = r.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) frame = r.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            return frame == null ? null : fit(frame, size);
        } catch (RuntimeException e) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static int exifOrientation(File f) {
        try {
            return new ExifInterface(f.getPath()).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (IOException | RuntimeException e) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap rotate(Bitmap b, int orientation) {
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1, -1); break;
            default: return b;
        }
        Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        if (r != b) b.recycle();
        return r;
    }

    /** Scales down so the longest side is {@code size}; never scales up. */
    private static Bitmap fit(Bitmap b, int size) {
        int longest = Math.max(b.getWidth(), b.getHeight());
        if (longest <= size) return b;
        float f = size / (float) longest;
        Bitmap s = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * f)),
                Math.max(1, Math.round(b.getHeight() * f)), true);
        if (s != b) b.recycle();
        return s;
    }

    private static String key(File src, int size) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest((src.getPath() + "|" + src.lastModified() + "|" + src.length() + "|" + size)
                    .getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }
}
