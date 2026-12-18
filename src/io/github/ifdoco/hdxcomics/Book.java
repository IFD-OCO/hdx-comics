package io.github.ifdoco.hdxcomics;

import java.io.File;
import java.util.Locale;

final class Book {
    final File file;
    final String title, fmt;
    final long size, modified, opened;
    final boolean hasCover;
    String detail;

    Book(File file, long opened) {
        this.file = file;
        this.opened = opened;
        String name = file.getName();
        title = name.substring(0, name.lastIndexOf('.'));
        fmt = extension(file);
        size = file.length();
        modified = file.lastModified();
        hasCover = !"pdf".equals(fmt);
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
