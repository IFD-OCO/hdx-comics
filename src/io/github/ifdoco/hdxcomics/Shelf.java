package io.github.ifdoco.hdxcomics;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Read-only local inventory. The source books are never renamed, imported or removed. */
final class Shelf {
    private final SharedPreferences history, pages, metadata;

    Shelf(Context context) {
        history = context.getSharedPreferences("history", Context.MODE_PRIVATE);
        pages = context.getSharedPreferences("reader-pages", Context.MODE_PRIVATE);
        metadata = context.getSharedPreferences("shelf-metadata-v2", Context.MODE_PRIVATE);
    }

    private static File root() throws IOException {
        return new File(Environment.getExternalStorageDirectory().getCanonicalFile(), "Books");
    }

    static boolean allowed(File file) throws IOException {
        File base = root(), parent = file.getParentFile();
        return base.equals(base.getCanonicalFile()) && parent != null
                && (base.equals(parent) || base.equals(parent.getParentFile()))
                && Book.supported(Book.extension(file)) && file.equals(file.getCanonicalFile())
                && file.isFile() && file.canRead();
    }

    void opened(File file) {
        history.edit().putLong(file.getAbsolutePath(), System.currentTimeMillis()).apply();
    }

    List<Book> scan(int sort) throws IOException {
        List<Book> books = new ArrayList<>();
        File dir = root();
        if (!dir.equals(dir.getCanonicalFile())) throw new IOException();
        String state = Environment.getExternalStorageState();
        if (!Environment.MEDIA_MOUNTED.equals(state)
                && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) throw new IOException();
        Set<String> stale = new HashSet<>(metadata.getAll().keySet());
        SharedPreferences.Editor edits = metadata.edit();
        if (dir.exists()) scan(dir, books, true, edits, stale);
        for (String missing : stale) edits.remove(missing);
        edits.apply();
        Collections.sort(books, (a,b) -> Book.compare(a, b, sort));
        return books;
    }

    private ShelfMetadata metadata(File f, String key, long size, long modified,
                                   SharedPreferences.Editor edits) {
        String stamp = size + ":" + modified + "\n";
        String value = metadata.getString(key, null);
        if (value != null && value.startsWith(stamp)) {
            int separator = value.indexOf('\n', stamp.length());
            if (separator >= 0)
                return new ShelfMetadata(value.substring(stamp.length(), separator),
                        value.substring(separator + 1));
        }
        ShelfMetadata info = ShelfMetadata.read(f);
        edits.putString(key, stamp + info.title + "\n" + info.author);
        return info;
    }

    private void scan(File dir, List<Book> books, boolean first, SharedPreferences.Editor edits,
                      Set<String> stale) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            if (first) throw new IOException();
            return;
        }
        for (File f : files) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (!f.equals(f.getCanonicalFile())) continue;
            if (f.isDirectory()) {
                if (first) scan(f, books, false, edits, stale);
            } else if (allowed(f)) {
                String key = f.getAbsolutePath();
                long size = f.length(), modified = f.lastModified();
                stale.remove(key);
                ShelfMetadata info = "pdf".equals(Book.extension(f)) ? ShelfMetadata.EMPTY
                        : metadata(f, key, size, modified, edits);
                int pos = pages.getInt(key, -1), count = pages.getInt(key + ":count", 0);
                int end = pages.getInt(key + ":progressEnd", pos);
                books.add(new Book(f, size, modified, history.getLong(key, 0), info, pos, end, count));
            }
        }
    }
}
