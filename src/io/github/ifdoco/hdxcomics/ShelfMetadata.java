package io.github.ifdoco.hdxcomics;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;

/** Reads bounded metadata fields in record zero; never reads an image or text record. */
final class ShelfMetadata {
    static final ShelfMetadata EMPTY = new ShelfMetadata("", "");
    private static final int MAX_FIELD = 16384, MAX_METADATA = 131072, MAX_ENTRIES = 4096;
    final String title, author;

    ShelfMetadata(String title, String author) {
        this.title = title;
        this.author = author;
    }

    private static long uint(RandomAccessFile in, long at) throws IOException {
        in.seek(at);
        return in.readInt() & 0xffffffffL;
    }

    private static String text(RandomAccessFile in, long at, long length, Charset charset)
            throws IOException {
        if (length <= 0 || length > MAX_FIELD) return "";
        byte[] bytes = new byte[(int) length];
        in.seek(at);
        in.readFully(bytes);
        int n = 0;
        while (n < bytes.length && bytes[n] != 0) n++;
        try {
            String raw = charset.newDecoder().decode(ByteBuffer.wrap(bytes, 0, n)).toString();
            StringBuilder clean = new StringBuilder(raw.length());
            boolean space = false;
            for (int i = 0; i < raw.length(); i++) {
                char ch = raw.charAt(i);
                if (Character.isISOControl(ch) || Character.isWhitespace(ch)
                        || ch == 0xfffe || ch == 0xffff) { space = clean.length() > 0; continue; }
                if (space) clean.append(' ');
                clean.append(ch);
                space = false;
            }
            return clean.toString();
        } catch (CharacterCodingException malformed) { return ""; }
    }

    static ShelfMetadata read(File file) {
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            long size = in.length();
            if (size < 86 || uint(in, 60) != 0x424f4f4b || uint(in, 64) != 0x4d4f4249)
                return EMPTY;
            in.seek(76);
            int records = in.readUnsignedShort();
            long tableEnd = 78 + 8L * records;
            if (records < 1 || tableEnd > size) return EMPTY;
            long rec = uint(in, 78), end = records == 1 ? size : uint(in, 86);
            long mobi = rec + 16;
            if (rec < tableEnd || end > size || mobi + 16 > end || uint(in, mobi) != 0x4d4f4249)
                return EMPTY;
            long header = uint(in, mobi + 4), encoding = uint(in, mobi + 12);
            if (header < 16 || header > end - mobi || (encoding != 65001 && encoding != 1252))
                return EMPTY;
            Charset charset = Charset.forName(encoding == 65001 ? "UTF-8" : "windows-1252");
            String updated = "", full = "";
            StringBuilder authors = new StringBuilder();
            if (header >= 76) {
                long at = rec + uint(in, mobi + 68), len = uint(in, mobi + 72);
                if (at >= mobi + header && at <= end && len <= end - at)
                    full = text(in, at, len, charset);
            }
            // EXTH flags sit at record offset 0x80, i.e. 112 bytes after the MOBI magic.
            if (header >= 116 && (uint(in, mobi + 112) & 0x40) != 0) {
                long exth = mobi + header;
                if (exth + 12 > end || uint(in, exth) != 0x45585448) return EMPTY;
                long len = uint(in, exth + 4), count = uint(in, exth + 8);
                if (len < 12 || len > end - exth || count > (len - 12) / 8 || count > MAX_ENTRIES)
                    return EMPTY;
                long stop = exth + len, at = exth + 12, textBytes = 0;
                for (int i = 0; i < count; i++) {
                    if (at + 8 > stop) return EMPTY;
                    long type = uint(in, at), bytes = uint(in, at + 4);
                    if (bytes < 8 || bytes > stop - at) return EMPTY;
                    if ((type == 503 && updated.isEmpty()) || type == 100) {
                        textBytes += bytes - 8;
                        if (textBytes > MAX_METADATA) return EMPTY;
                        String value = text(in, at + 8, bytes - 8, charset);
                        if (type == 503) updated = value;
                        else if (!value.isEmpty()) {
                            if (authors.length() > 0) authors.append(", ");
                            authors.append(value);
                        }
                    }
                    at += bytes;
                }
            }
            // The full name is the short display title; EXTH 503 often adds a label in brackets.
            String title = !full.isEmpty() ? full : updated;
            if (title.isEmpty()) {
                String pdb = text(in, 0, 32, charset);
                // Kindle store files use an opaque "CR!..." id here; the file name reads better.
                if (!pdb.matches("CR![0-9A-Z]+")) title = pdb;
            }
            return new ShelfMetadata(title, authors.toString());
        } catch (IOException | SecurityException unreadable) { return EMPTY; }
    }
}
