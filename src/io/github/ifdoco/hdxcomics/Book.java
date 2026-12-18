package io.github.ifdoco.hdxcomics;

import java.io.File;
import java.util.Locale;

final class Book {
    static final int RECENT = 0, TITLE = 1, ADDED = 2;
    final File file;
    final String title, author, fmt, detail;
    final long size, modified, opened;
    final boolean hasCover;
    final int progress, total;

    Book(File file, long size, long modified, long opened, ShelfMetadata info,
         int pos, int end, int count) {
        this.file = file;
        this.size = size;
        this.modified = modified;
        this.opened = opened;
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        title = !info.title.isEmpty() ? info.title : dot > 0 ? name.substring(0, dot) : name;
        author = info.author;
        fmt = extension(file);
        hasCover = !"pdf".equals(fmt);
        total = hasCover && pos >= 0 && pos < count ? count : 0;
        // A saved spread can show the page after its anchor; the cover is always single.
        progress = total == 0 ? 0 : 1 + (pos > 0 && end == pos + 1 && end < count ? end : pos);
        detail = !hasCover ? "PDF \u00b7 opens in Kindle" : total == 0 ? author
                : progress == total ? "Finished" : progress + " / " + total;
    }

    boolean inProgress() { return progress > 0 && progress < total; }

    static int compare(Book a, Book b, int mode) {
        int cmp = mode == RECENT ? Long.compare(b.opened, a.opened)
                : mode == ADDED ? Long.compare(b.modified, a.modified) : 0;
        if (cmp == 0) cmp = natural(a.title, b.title);
        if (cmp == 0) cmp = natural(a.author, b.author);
        if (cmp == 0) cmp = natural(a.file.getName(), b.file.getName());
        if (cmp == 0) cmp = a.file.getName().compareTo(b.file.getName());
        return cmp != 0 ? cmp : a.file.compareTo(b.file);
    }

    private static int digit(char ch) {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= '\uff10' && ch <= '\uff19') return ch - '\uff10';
        return -1;
    }

    // Compare digit runs as numbers without parsing a fixed-width integer.
    static int natural(String a, String b) {
        int i = 0, j = 0, n = a.length(), m = b.length();
        while (i < n && j < m) {
            char x = a.charAt(i), y = b.charAt(j);
            int dx = digit(x), dy = digit(y);
            if (dx >= 0 && dy >= 0) {
                int ie = i + 1, je = j + 1;
                while (ie < n && digit(a.charAt(ie)) >= 0) ie++;
                while (je < m && digit(b.charAt(je)) >= 0) je++;
                while (i < ie && digit(a.charAt(i)) == 0) i++;
                while (j < je && digit(b.charAt(j)) == 0) j++;
                int cmp = (ie - i) - (je - j);
                if (cmp != 0) return cmp;
                while (i < ie) {
                    cmp = digit(a.charAt(i++)) - digit(b.charAt(j++));
                    if (cmp != 0) return cmp;
                }
            } else {
                int cx = dx >= 0 ? '0' + dx : Character.toLowerCase(x);
                int cy = dy >= 0 ? '0' + dy : Character.toLowerCase(y);
                if (cx != cy) return cx - cy;
                i++;
                j++;
            }
        }
        return (n - i) - (m - j);
    }

    static String extension(File f) {
        String s = f.getName();
        int dot = s.lastIndexOf('.');
        return dot < 0 ? "" : s.substring(dot + 1).toLowerCase(Locale.US);
    }

    static boolean supported(String fmt) {
        return "azw3".equals(fmt) || "azw".equals(fmt) ||
               "mobi".equals(fmt) || "pdf".equals(fmt);
    }

    static String mime(File f) {
        String format = extension(f);
        if ("pdf".equals(format)) return "application/pdf";
        if ("mobi".equals(format)) return "application/x-mobipocket-ebook";
        return "application/x-mobi8-ebook";
    }
}
