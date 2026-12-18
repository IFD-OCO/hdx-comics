package io.github.ifdoco.hdxcomics;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class Covers {
    private static final int WORKERS = 3;
    private static final long MAX_DISK_BYTES = 50L * 1024 * 1024;

    // Activities can briefly overlap. Keep disk writes and pruning exclusive.
    private static final Object DISK_LOCK = new Object();
    private static final Set<File> activeParts = new HashSet<>();

    private final File dir;
    private long diskBytes;
    private boolean diskReady;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Job> pending = new HashSet<>(); // UI thread only
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            WORKERS, WORKERS, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingDeque<Runnable>() {
                @Override public boolean offer(Runnable job) { return offerFirst(job); }
            }, work -> new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                work.run();
            }, "HdxComicsCovers"));
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(
            (int)Math.min(Runtime.getRuntime().maxMemory() / 4, 32L * 1024 * 1024)) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getByteCount(); }
    };

    Covers(File root) {
        dir = new File(root, "covers");
    }

    void clear() {
        for (Job job : pending) {
            if (job.view.getTag() == job) job.view.setTag(null);
            job.cancel(true);
        }
        pending.clear();
        workers.getQueue().clear();
        main.removeCallbacksAndMessages(null);
    }

    void release() {
        clear();
        workers.shutdownNow();
        cache.evictAll();
    }

    void unbind(ImageView view) {
        Object previous = view.getTag();
        view.setTag(null);
        if (previous instanceof Job) {
            Job job = (Job)previous;
            workers.remove(job);
            job.cancel(true);
            pending.remove(job);
        }
        view.setImageDrawable(null);
        view.setVisibility(View.INVISIBLE);
    }

    void bind(ImageView view, Book book, int width) {
        unbind(view);
        if (book == null || !book.hasCover || workers.isShutdown()) return;
        String key = width + "\n" + book.file + "\n" + book.modified + "\n" + book.size;
        Bitmap hit = cache.get(key);
        if (hit != null) {
            show(view, hit);
            return;
        }
        Job job = new Job(view, key, book, width);
        view.setTag(job);
        pending.add(job);
        workers.execute(job);
    }

    private static void show(ImageView view, Bitmap image) {
        view.setImageBitmap(image);
        view.setVisibility(View.VISIBLE);
    }

    private final class Job extends FutureTask<Bitmap> {
        final ImageView view;

        Job(ImageView view, String key, Book book, int width) {
            super(() -> Covers.this.loadImage(key, book, width));
            this.view = view;
        }

        @Override protected void done() {
            if (isCancelled()) return;
            main.post(() -> {
                pending.remove(this);
                if (view.getTag() != this) return;
                view.setTag(null);
                try {
                    Bitmap image = get();
                    if (image != null) show(view, image);
                } catch (ExecutionException ignored) {
                    // The title stays visible if the picture cannot be loaded.
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }
    }

    private Bitmap loadImage(String key, Book book, int width) throws IOException {
        checkCancelled();
        Bitmap hit = cache.get(key);
        if (hit != null) return hit;
        try {
            Bitmap image = load(Paths.key(key), book, width);
            checkCancelled();
            if (image != null) cache.put(key, image);
            return image;
        } catch (OutOfMemoryError lowMemory) {
            cache.evictAll();
            return null;
        }
    }

    private Bitmap load(String key, Book book, int width) throws IOException {
        prepareDisk();
        checkCancelled();
        File jpg = new File(dir, key + ".jpg");
        if (jpg.isFile()) {
            Bitmap cached = decode(jpg, null, width);
            if (cached != null) {
                jpg.setLastModified(System.currentTimeMillis());
                return cached;
            }
        }
        checkCancelled();
        byte[] data = MobiCover.read(book.file);
        checkCancelled();
        Bitmap image = data == null ? null : decode(null, data, width);
        checkCancelled();
        if (image != null) save(image, jpg);
        return image;
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    private void prepareDisk() {
        synchronized (DISK_LOCK) {
            if (diskReady) return;
            dir.mkdirs();
            prune();
            diskReady = true;
        }
    }

    private File createPart() throws IOException {
        synchronized (DISK_LOCK) {
            File part = File.createTempFile("cover-", ".part", dir);
            activeParts.add(part);
            return part;
        }
    }

    private void discardPart(File part) {
        synchronized (DISK_LOCK) {
            part.delete();
            activeParts.remove(part);
        }
    }

    private void save(Bitmap image, File jpg) {
        File part = null;
        try {
            part = createPart();
            // Compression can run in parallel. Publish only the complete file.
            try (FileOutputStream out = new FileOutputStream(part)) {
                if (!image.compress(Bitmap.CompressFormat.JPEG, 82, out)) return;
            }
            publish(part, jpg);
        } catch (IOException ignored) {
            // A disk-cache write failure does not prevent display.
        } finally {
            if (part != null) discardPart(part);
        }
    }

    private void publish(File part, File jpg) throws InterruptedIOException {
        synchronized (DISK_LOCK) {
            checkCancelled();
            long oldSize = jpg.isFile() ? jpg.length() : 0;
            if (part.renameTo(jpg)) {
                diskBytes += jpg.length() - oldSize;
                if (diskBytes > MAX_DISK_BYTES) prune();
            }
        }
    }

    private static Bitmap decode(File path, byte[] data, int width) {
        int height = width * 3 / 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        read(path, data, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        options.inSampleSize = 1;
        while (options.outWidth / options.inSampleSize > 2 * width
                || options.outHeight / options.inSampleSize > 2 * height) {
            options.inSampleSize *= 2;
        }
        Bitmap bitmap = read(path, data, options);
        if (bitmap == null) return null;
        float scale = Math.min((float)width / bitmap.getWidth(), (float)height / bitmap.getHeight());
        if (scale < 1) {
            Bitmap small = Bitmap.createScaledBitmap(bitmap,
                    Math.max(1, Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            if (small != bitmap) bitmap.recycle();
            bitmap = small;
        }
        bitmap.setDensity(Bitmap.DENSITY_NONE);
        return bitmap;
    }

    private static Bitmap read(File file, byte[] data, BitmapFactory.Options options) {
        return data == null ? BitmapFactory.decodeFile(file.getPath(), options)
                : BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    // Caller holds DISK_LOCK. Parallel readers can still decode complete files.
    private void prune() {
        File[] files = dir.listFiles();
        if (files == null) return;
        List<File> images = new ArrayList<>();
        diskBytes = 0;
        for (File file : files) {
            if (!file.isFile()) continue;
            if (file.getName().endsWith(".part")) {
                if (!activeParts.contains(file)) file.delete();
            } else if (file.getName().endsWith(".jpg")) {
                images.add(file);
                diskBytes += file.length();
            }
        }
        if (diskBytes <= MAX_DISK_BYTES) return;
        Collections.sort(images, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File file : images) {
            long size = file.length();
            if (file.delete()) diskBytes -= size;
            if (diskBytes <= MAX_DISK_BYTES * 9 / 10) break;
        }
    }
}
