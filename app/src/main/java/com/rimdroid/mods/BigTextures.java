package com.rimdroid.mods;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Halves the oversized pictures of the installed mods, on the player's request (Mods screen): PNG and
 * JPG files under a Textures folder of Mods/ with a side of {@link #MIN_SIDE} or more are halved until
 * they are under it. The files themselves change; downloading the mod again brings the originals back.
 * Core, the DLC and DDS files are never touched.
 */
public final class BigTextures {
    private static final String TAG = "RimDroid/BigTextures";
    public static final int MIN_SIDE = 2048;

    /** One oversized picture. */
    public static final class Item {
        public final File file;
        public final int width, height;
        public final long bytes;
        Item(File file, int width, int height) {
            this.file = file; this.width = width; this.height = height; this.bytes = file.length();
        }
    }

    private BigTextures() {}

    /** The oversized pictures of every mod in this Mods folder (reads headers only; off the UI thread). */
    public static List<Item> find(File modsDir) {
        List<Item> out = new ArrayList<>();
        File[] mods = modsDir.listFiles();
        if (mods != null) for (File m : mods) if (m.isDirectory()) walk(m, false, out);
        return out;
    }

    private static void walk(File dir, boolean inTextures, List<Item> out) {
        File[] entries = dir.listFiles();
        if (entries == null) return;
        Set<String> names = new HashSet<>();
        for (File f : entries) names.add(f.getName().toLowerCase(Locale.ROOT));
        for (File f : entries) {
            String name = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory()) {
                if (!name.startsWith(".")) walk(f, inTextures || name.equals("textures"), out);
                continue;
            }
            int dot = name.lastIndexOf('.');
            if (!inTextures || dot < 0) continue;
            String ext = name.substring(dot);
            if (!ext.equals(".png") && !ext.equals(".jpg") && !ext.equals(".jpeg")) continue;
            if (names.contains(name.substring(0, dot) + ".dds")) continue;   // the game loads the DDS instead
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (Math.max(o.outWidth, o.outHeight) >= MIN_SIDE) out.add(new Item(f, o.outWidth, o.outHeight));
        }
    }

    /** Replaces the file with its smaller copy; the bytes saved, or 0 when it was left as it is. */
    public static long shrink(Item item) {
        int shift = 1;
        while (Math.max(item.width, item.height) >> shift >= MIN_SIDE) shift++;
        // Multiples of 4: the GPU's compressed formats take no other size.
        int w = roundTo4(item.width >> shift), h = roundTo4(item.height >> shift);
        File tmp = new File(item.file.getPath() + ".tmp");
        Bitmap src = null, dst = null;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            o.inPremultiplied = false;   // straight alpha: the colour under transparent pixels matters
            o.inScaled = false;
            src = BitmapFactory.decodeFile(item.file.getAbsolutePath(), o);
            if (src == null) return 0;
            dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            dst.setPremultiplied(false);
            dst.setHasAlpha(src.hasAlpha());
            scale(src, dst);
            boolean png = item.file.getName().toLowerCase(Locale.ROOT).endsWith(".png");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                if (!dst.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, png ? 100 : 92, out))
                    throw new IOException("cannot encode");
            }
            long saved = item.bytes - tmp.length();
            // A palette PNG can come out bigger than it was: not worth it then.
            if (tmp.length() == 0 || saved <= 0) return 0;
            if (!tmp.renameTo(item.file)) throw new IOException("cannot replace");
            return saved;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, item.file + " left as it is: " + e);
            return 0;
        } finally {
            if (src != null) src.recycle();
            if (dst != null) dst.recycle();
            if (tmp.exists() && !tmp.delete()) Log.w(TAG, "cannot delete " + tmp);
        }
    }

    private static int roundTo4(int v) { return Math.max(4, (v + 2) / 4 * 4); }

    /** Each target pixel is the average of the source pixels it covers. Colours are weighted by alpha,
     *  so a transparent background does not bleed into the edges; where everything is transparent the
     *  plain average keeps the hidden colour, which the GPU's filtering reads. Row by row: a big
     *  picture does not fit into the Java heap as a whole. */
    private static void scale(Bitmap src, Bitmap dst) {
        int sw = src.getWidth(), sh = src.getHeight(), dw = dst.getWidth(), dh = dst.getHeight();
        int[] row = new int[dw], in = new int[0];
        for (int y = 0; y < dh; y++) {
            int y0 = (int) ((long) y * sh / dh), y1 = Math.max(y0 + 1, (int) ((long) (y + 1) * sh / dh));
            int rows = y1 - y0;
            if (in.length < sw * rows) in = new int[sw * rows];
            src.getPixels(in, 0, sw, 0, y0, sw, rows);
            for (int x = 0; x < dw; x++) {
                int x0 = (int) ((long) x * sw / dw), x1 = Math.max(x0 + 1, (int) ((long) (x + 1) * sw / dw));
                long a = 0, r = 0, g = 0, b = 0, pr = 0, pg = 0, pb = 0;
                int n = rows * (x1 - x0);
                for (int j = 0; j < rows; j++) {
                    for (int i = x0; i < x1; i++) {
                        int p = in[j * sw + i];
                        int pa = p >>> 24, cr = p >> 16 & 255, cg = p >> 8 & 255, cb = p & 255;
                        a += pa;
                        r += cr; g += cg; b += cb;
                        pr += (long) cr * pa; pg += (long) cg * pa; pb += (long) cb * pa;
                    }
                }
                row[x] = a > 0
                        ? pack((a + n / 2) / n, (pr + a / 2) / a, (pg + a / 2) / a, (pb + a / 2) / a)
                        : pack(0, r / n, g / n, b / n);
            }
            dst.setPixels(row, 0, dw, 0, y, dw, 1);
        }
    }

    private static int pack(long a, long r, long g, long b) {
        return (int) (a << 24 | r << 16 | g << 8 | b);
    }
}
