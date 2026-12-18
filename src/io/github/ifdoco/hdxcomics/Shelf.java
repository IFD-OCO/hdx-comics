package io.github.ifdoco.hdxcomics;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Read-only local inventory. The source books are never renamed, imported or removed. */
final class Shelf {
    private final SharedPreferences history, pages;

    Shelf(Context context) {
        history = context.getSharedPreferences("history", Context.MODE_PRIVATE);
        pages = context.getSharedPreferences("reader-pages", Context.MODE_PRIVATE);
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

    List<Book> scan() throws IOException {
        List<Book> books = new ArrayList<>();
        File dir = root();
        if (!dir.equals(dir.getCanonicalFile())) throw new IOException();
        String state = Environment.getExternalStorageState();
        if (!Environment.MEDIA_MOUNTED.equals(state)
                && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) throw new IOException();
        if (dir.exists()) scan(dir, books, true);
        Collections.sort(books, (a,b) -> {
            int order = Long.compare(b.opened, a.opened);
            if (order == 0) order = Long.compare(b.modified, a.modified);
            return order != 0 ? order : a.title.compareToIgnoreCase(b.title);
        });
        return books;
    }

    private void scan(File dir, List<Book> books, boolean first) throws IOException {
        File[] files = dir.listFiles();
        if (files == null) {
            if (first) throw new IOException();
            return;
        }
        for (File f : files) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (!f.equals(f.getCanonicalFile())) continue;
            if (f.isDirectory()) {
                if (first) scan(f, books, false);
            } else if (allowed(f)) {
                String key = f.getAbsolutePath();
                Book b = new Book(f,history.getLong(key, 0));
                int pos = pages.getInt(key, -1), count = pages.getInt(key + ":count", 0);
                int end = pages.getInt(key + ":progressEnd", pos);
                if (pos >= 0 && pos < count) {
                    int visible = end == pos + 1 && end < count && pos > 0 ? end : pos;
                    b.detail = "Page " + (visible + 1) + " of " + count;
                } else {
                    b.detail = b.fmt.toUpperCase(Locale.US);
                }
                books.add(b);
            }
        }
    }
}
