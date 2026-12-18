package io.github.ifdoco.hdxcomics;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** All cache state lives on the UI thread. A single worker decodes one JPEG at a time. */
final class PageCache {
    interface Listener {
        void ready(int page);
        void unreadable();
    }

    private static final int[] PRIORITY = {1, -1, 2, -2};
    private static final long MIB = 1024L * 1024L;
    private final long budget;
    private final Handler main = new Handler();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    // Half for one selected sheet (one full page or two half pages).
    // Half for previews: two on each side plus up to two retained on the sheet.
    private final HashMap<Integer, Bitmap> previews = new HashMap<>();
    private Bitmap first, second;
    private SpreadPlan plan;
    private final File book;
    private final long[] starts;
    private final int[] sizes;
    private final boolean[] skipPreview;
    private final Listener listener;
    private int current, end, direction = 1, width, height, generation;
    private boolean running, busy, closed;

    PageCache(Context context, File file, long[] offsets, int[] lengths, Listener listener) {
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        long heap = Runtime.getRuntime().maxMemory();
        if (am != null && am.getLargeMemoryClass() > 0)
            heap = Math.min(heap, am.getLargeMemoryClass() * MIB);
        // Allow room for the outgoing slide, decode scratch space and the book list.
        budget = Math.min(64 * MIB, heap / 4);
        book = file;
        starts = offsets;
        sizes = lengths;
        skipPreview = new boolean[lengths.length];
        this.listener = listener;
    }

    Bitmap get(int page) {
        if (page == current && first != null) return first;
        if (page == end && second != null) return second;
        return previews.get(page);
    }

    // The caller re-anchors the focus and calls select before decoding resumes.
    void configure(int w, int h, SpreadPlan layout) {
        width = w;
        height = h;
        plan = layout;
        generation++;
        first = second = null;
        previews.clear();
        Arrays.fill(skipPreview, false);
    }

    void select(int page) {
        if (page != current) {
            direction = page > current ? 1 : -1;
            current = page;
            first = second = null;
        }
        end = Math.max(current, plan.second(current));
        trim();
        schedule();
    }

    void setRunning(boolean active) {
        running = active;
        trim();
        schedule();
    }

    private void trim() {
        Iterator<Integer> it = previews.keySet().iterator();
        while (it.hasNext()) {
            int page = it.next();
            if (!running || !nearby(page)) it.remove();
        }
        // Never recycle an image that has been passed to the UI (it may still be sliding).
    }

    void close() {
        closed = true;
        worker.shutdownNow();
        previews.clear();
        first = second = null;
    }

    private boolean nearby(int page) {
        return page >= current - 2 && page <= end + 2;
    }

    // Only the current sheet gets sharp decodes. Previews are always smaller.
    private void schedule() {
        if (closed || !running || busy || plan == null) return;
        if (first == null) {
            decode(current, true);
            return;
        }
        if (end != current && second == null) {
            decode(end, true);
            return;
        }
        for (int distance : PRIORITY) {
            int offset = distance * direction;
            int page = (offset > 0 ? end : current) + offset;
            if (page < 0 || page >= sizes.length) continue;
            if (skipPreview[page] || previews.containsKey(page)) continue;
            decode(page, false);
            return;
        }
    }

    private void decode(int page, boolean sharp) {
        boolean paired = plan.second(page) >= 0;
        int pageWidth = paired ? width / 2 : width;
        int w = sharp ? pageWidth : Math.max(1, pageWidth / 2);
        int h = sharp ? height : Math.max(1, height / 2);
        int previewsCap = SpreadPlan.enabled(width, height) ? 12 : 10;
        long cap = budget / (sharp ? (paired ? 4 : 2) : previewsCap);
        int version = generation;
        busy = true;
        worker.execute(() -> {
            Bitmap result = load(page, w, h, sharp, cap);
            main.post(() -> complete(page, result, sharp, version));
        });
    }

    private void complete(int page, Bitmap image, boolean sharp, int version) {
        busy = false;
        if (closed || !running || version != generation ||
                (sharp ? page != current && page != end : !nearby(page))) {
            if (image != null) image.recycle(); // never passed to the UI
        } else if (sharp) {
            Bitmap preview = previews.get(page);
            if (image == null && preview == null) {
                listener.unreadable();
                return;
            }
            if (image != null && preview != null && image.getWidth() < preview.getWidth()) {
                image.recycle();
                image = null;
            }
            Bitmap best = image != null ? image : preview;
            if (page == current) first = best;
            else second = best;
            listener.ready(page);
        } else if (image == null) {
            // A failed speculative decode does not make the selected page unreadable.
            skipPreview[page] = true;
        } else {
            previews.put(page, image);
            listener.ready(page);
        }
        schedule();
    }

    // Limit each decode to a single record without allocating a JPEG-sized byte[].
    private static final class RecordStream extends InputStream {
        private final RandomAccessFile file;
        private int remaining;

        RecordStream(RandomAccessFile file, long start, int size) throws IOException {
            this.file = file;
            file.seek(start);
            remaining = size;
        }

        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            remaining--;
            return file.read();
        }

        @Override public int read(byte[] buffer, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (remaining <= 0) return -1;
            int n = file.read(buffer, off, Math.min(remaining, len));
            if (n > 0) remaining -= n;
            return n;
        }
    }

    private Bitmap load(int page, int targetW, int targetH, boolean sharp, long cap) {
        try (RandomAccessFile input = new RandomAccessFile(book, "r")) {
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(new RecordStream(input, starts[page], sizes[page]), null, opt);
            int w = opt.outWidth, h = opt.outHeight;
            if (w <= 0 || h <= 0) return null;
            opt.inJustDecodeBounds = false;
            opt.inScaled = false;
            int sample = 1;
            while (w / (sample * 2) >= targetW || h / (sample * 2) >= targetH) sample *= 2;
            boolean color = sharp && (long) targetW * targetH * 4 <= cap;
            // Bound the private intermediate as well as the bitmap retained in the cache.
            long scratch = cap * 2;
            if (pixels(w, h, sample) > scratch / 4) color = false;
            while (pixels(w, h, sample) > scratch / 2) sample *= 2;
            for (int attempt = 0; attempt < 4; attempt++, sample *= 2) {
                if (Thread.currentThread().isInterrupted()) return null;
                Bitmap raw = null;
                try {
                    opt.inPreferredConfig = color && attempt == 0
                            ? Bitmap.Config.ARGB_8888 : Bitmap.Config.RGB_565;
                    opt.inDither = opt.inPreferredConfig == Bitmap.Config.RGB_565;
                    opt.inSampleSize = sample;
                    raw = BitmapFactory.decodeStream(
                            new RecordStream(input, starts[page], sizes[page]), null, opt);
                    if (raw == null) continue;
                    float fit = Math.min((float) targetW / raw.getWidth(),
                            (float) targetH / raw.getHeight());
                    if (fit < 1f) {
                        Bitmap scaled = Bitmap.createScaledBitmap(raw,
                                Math.max(1, Math.round(raw.getWidth() * fit)),
                                Math.max(1, Math.round(raw.getHeight() * fit)), true);
                        if (scaled != raw) raw.recycle();
                        raw = scaled;
                    }
                    if (raw.getAllocationByteCount() <= cap) {
                        Bitmap result = raw;
                        raw = null;
                        return result;
                    }
                } catch (OutOfMemoryError lowMemory) {
                    // Retry at half the linear resolution. Never retry indefinitely.
                } finally {
                    if (raw != null) raw.recycle();
                }
            }
        } catch (IOException | RuntimeException | OutOfMemoryError failed) {
            return null;
        }
        return null;
    }

    private static long pixels(int w, int h, int sample) {
        return ((w + (long) sample - 1) / sample) * ((h + (long) sample - 1) / sample);
    }
}
