package io.github.ifdoco.hdxcomics;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.UUID;

/** One opaque, read-only grant. No caller-supplied path is ever opened. */
public final class BookProvider extends ContentProvider {
    private static final String AUTHORITY = "io.github.ifdoco.hdxcomics.book";
    private static volatile Grant current;

    private static final class Grant {
        final File file;
        final Uri uri;
        final long size, modified;

        Grant(File file) {
            this.file = file;
            uri = new Uri.Builder().scheme("content").authority(AUTHORITY)
                    .appendPath(UUID.randomUUID().toString() + "." + Book.extension(file)).build();
            size = file.length();
            modified = file.lastModified();
        }
    }

    private static boolean allowed(File file) throws IOException {
        return Shelf.allowed(file);
    }

    static Uri forBook(File book) throws IOException {
        File file = book.getCanonicalFile();
        if (!allowed(file)) throw new FileNotFoundException();
        Grant grant = new Grant(file);
        current = grant;
        return grant.uri;
    }

    private static File find(Uri uri) {
        Grant grant = current;
        if (grant == null || !grant.uri.equals(uri)) return null;
        File f = grant.file;
        try {
            if (allowed(f) && f.length() == grant.size && f.lastModified() == grant.modified) return f;
        } catch (IOException | SecurityException ignored) { }
        return null;
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        File file = find(uri);
        return file == null ? null : Book.mime(file);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = find(uri);
        if (file == null || !"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String where, String[] args, String sort) {
        File file = find(uri);
        if (file == null) return null;
        if (projection == null) projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        ArrayList<String> names = new ArrayList<>();
        ArrayList<Object> values = new ArrayList<>();
        for (String name : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(name)) values.add(file.getName());
            else if (OpenableColumns.SIZE.equals(name)) values.add(file.length());
            else continue;
            names.add(name);
        }
        if (names.isEmpty()) return null;
        MatrixCursor result = new MatrixCursor(names.toArray(new String[names.size()]), 1);
        result.addRow(values);
        return result;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
}
