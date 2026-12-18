package io.github.ifdoco.hdxcomics;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Java. The order of image references in the text takes precedence over storage order. */
final class AzwPages {
    private static final int MAX_PAGES = 4096;
    private static final int MAX_JPEG = 16 * 1024 * 1024;
    private static final Pattern IMAGE = Pattern.compile(
            "<(?:[a-z]+:)?(?:img|image)\\b[^<>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SOURCE = Pattern.compile(
            "\\bkindle:(embed|flow):([0-9a-v]+)|\\brecindex\\s*=\\s*['\"]?(\\d+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DIRECTION = Pattern.compile(
            "page-progression-direction\\s*=\\s*['\"]?(rtl|ltr)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG = Pattern.compile("<(/?)([a-zA-Z0-9:!-]*)[^<>]*>");

    final boolean rtl, sameOrder;
    final boolean[] single; // Wide or unclassified records, remapped into reading order.
    final int[] records, lengths;
    final long[] offsets;
    final int cover, thumbnail, flowCount;

    private AzwPages(long[] table, Metadata meta, List<Integer> physical, References refs,
                     boolean[] singleRecord) {
        rtl = meta.rtl;
        cover = meta.cover;
        thumbnail = meta.thumb;
        flowCount = refs.flows;
        sameOrder = physical.equals(refs.order);
        List<Integer> order = sameOrder ? physical : refs.order;
        records = new int[order.size()];
        lengths = new int[order.size()];
        offsets = new long[order.size()];
        single = new boolean[order.size()];
        for (int i = 0; i < order.size(); i++) {
            int r = order.get(i);
            records[i] = r;
            single[i] = singleRecord[r];
            offsets[i] = table[r];
            lengths[i] = (int) (table[r + 1] - table[r]);
        }
    }

    static AzwPages open(File book) {
        try (RandomAccessFile in = new RandomAccessFile(book, "r")) {
            in.seek(60);
            if (in.readInt() != 0x424f4f4b || in.readInt() != 0x4d4f4249) return null;
            in.seek(76);
            int count = in.readUnsignedShort();
            if (count < 3) return null;
            long[] table = new long[count + 1];
            byte[] entries = new byte[count * 8];
            in.readFully(entries);
            long min = 78 + entries.length;
            for (int i = 0; i < count; i++) {
                table[i] = number(entries, 8 * i) & 0xffffffffL;
                if (table[i] < min) return null;
                min = table[i];
            }
            table[count] = in.length();
            if (table[count] < min) return null;
            byte[] header = record(in, table, 0);
            Metadata meta = new Metadata(header, count);
            byte[] text = MobiText.readBytes(in, table, header);
            byte[] fdst = null;
            if (number(header, 36) >= 8 && number(header, 20) >= 184
                    && number(header, 196) > 1) {
                fdst = record(in, table, number(header, 192));
                if (number(fdst, 0) != 0x46445354 || number(fdst, 4) != 12
                        || number(fdst, 8) < 1 || number(fdst, 8) > (fdst.length - 12) / 8)
                    return null;
            }
            References refs = new References(meta, header, text, fdst, count);
            if (!refs.comic()) return null;

            // Scan only record headers. An EXTH cover absent from the book's spine is
            // a separate resource, even when its dimensions match a full page.
            ArrayList<Integer> physical = new ArrayList<>();
            HashSet<Integer> jpeg = new HashSet<>();
            byte[] prefix = new byte[512];
            // Reuse the existing background header pass; never guess the spread
            // while waiting for an asynchronous bitmap, including on a far seek.
            boolean[] singleRecord = new boolean[count];
            Arrays.fill(singleRecord, true);
            int large = 0;
            for (int i = meta.first; i < count; i++) {
                long size = table[i + 1] - table[i];
                if (Thread.currentThread().isInterrupted()) return null;
                if (size < 4 || i == meta.thumb) continue;
                int n = (int) Math.min(prefix.length, size);
                in.seek(table[i]);
                in.readFully(prefix, 0, n);
                if (number(prefix, 0) == 0x52455343 && size <= 1024 * 1024) {
                    meta.direction(new String(record(in, table, i), "UTF-8"));
                }
                if ((number(prefix, 0) >>> 8) != 0xffd8ff || size > MAX_JPEG) continue;
                if (i == meta.cover && !refs.used.contains(i)) continue;
                physical.add(i);
                jpeg.add(i);
                if (refs.used.contains(i) && fullPage(in, table[i], size, prefix, n, singleRecord, i))
                    large++;
            }
            if (!jpeg.containsAll(refs.used) || large * 4 < refs.used.size() * 3) return null;
            return new AzwPages(table, meta, physical, refs, singleRecord);
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    // Skip APP segments (which can themselves contain thumbnail JPEGs).
    private static boolean fullPage(RandomAccessFile in, long start, long size, byte[] b, int n,
                                    boolean[] singles, int index)
            throws IOException {
        int base = 0;
        for (int pos = 2; pos + 9 <= size && pos < 256 * 1024; ) {
            if (pos + 9 > base + n) {
                base = pos;
                n = (int) Math.min(b.length, size - pos);
                in.seek(start + pos);
                in.readFully(b, 0, n);
            }
            int p = pos - base;
            if ((b[p] & 255) != 255) return false;
            int kind = b[p + 1] & 255;
            if (kind >= 0xc0 && kind <= 0xc2) {
                int w = shortAt(b, p + 7), h = shortAt(b, p + 5);
                int length = shortAt(b, p + 2);
                singles[index] = length < 8 || pos + 2L + length > size || w == 0 || h == 0 || w > h;
                return Math.min(w, h) >= 320 && Math.max(w, h) >= 480;
            }
            int length = shortAt(b, p + 2);
            if (length < 2 || kind == 0xda || kind == 0xd9) return false;
            pos += length + 2;
        }
        return false;
    }

    private static final class Metadata {
        final int first;
        int cover = -1, thumb = -1;
        boolean rtl;

        Metadata(byte[] h, int count) throws IOException {
            int len = number(h, 20);
            if (number(h, 16) != 0x4d4f4249 || shortAt(h, 12) != 0 || len < 96
                    || len > h.length - 16) throw new IOException();
            first = number(h, 108);
            if (first <= shortAt(h, 8) || first >= count) throw new IOException();
            int exth = 16 + len;
            if (h.length - exth < 12 || number(h, exth) != 0x45585448) return;
            int size = number(h, exth + 4), items = number(h, exth + 8);
            if (size < 12 || size > h.length - exth || items < 0) throw new IOException();
            String mode = "", progression = "";
            int at = exth + 12, end = exth + size;
            for (int i = 0; i < items; i++) {
                if (at > end - 8) throw new IOException();
                int key = number(h, at), length = number(h, at + 4);
                if (length < 8 || length > end - at) throw new IOException();
                if ((key == 201 || key == 202) && length == 12) {
                    int offset = number(h, at + 8);
                    if (offset >= 0 && offset < count - first) {
                        if (key == 201) cover = first + offset;
                        else thumb = first + offset;
                    }
                }
                if (key == 525 || key == 527) {
                    String value = new String(h, at + 8, length - 8, "UTF-8").trim();
                    if (key == 527) progression = value;
                    else mode = value;
                }
                at += length;
            }
            rtl = mode.endsWith("-rl") || "rtl".equalsIgnoreCase(mode);
            if (!progression.isEmpty() && !"default".equalsIgnoreCase(progression))
                rtl = "rtl".equalsIgnoreCase(progression) || progression.endsWith("-rl");
        }

        void direction(String markup) {
            Matcher m = DIRECTION.matcher(markup);
            if (m.find()) rtl = "rtl".equalsIgnoreCase(m.group(1));
        }
    }

    private static final class References {
        final ArrayList<Integer> order = new ArrayList<>();
        final HashSet<Integer> used = new HashSet<>();
        int flows;
        final String main;

        References(Metadata meta, byte[] h, byte[] text, byte[] fdst, int count) throws IOException {
            main = fdst == null ? MobiText.decode(text, h) : flow(text, fdst, 0, h);
            meta.direction(main);
            Matcher image = IMAGE.matcher(main);
            int totalFlowBytes = 0;
            while (image.find()) {
                Matcher src = source(image.group());
                if ("flow".equalsIgnoreCase(src.group(1))) {
                    int id = Integer.parseInt(src.group(2), 32);
                    if (fdst == null || id < 1 || id >= number(fdst, 8)) throw new IOException();
                    String svg = flow(text, fdst, id, h);
                    totalFlowBytes += svg.length();
                    if (totalFlowBytes > 4 * 1024 * 1024) throw new IOException();
                    Matcher nested = IMAGE.matcher(svg);
                    if (!nested.find()) throw new IOException();
                    src = source(nested.group());
                    if (nested.find() || !"embed".equalsIgnoreCase(src.group(1))) throw new IOException();
                    flows++;
                }
                int relative = src.group(3) != null ? Integer.parseInt(src.group(3))
                        : Integer.parseInt(src.group(2), 32);
                if (relative < 1 || relative > count - meta.first) throw new IOException();
                int r = meta.first + relative - 1;
                if (r == meta.thumb || (r == meta.cover && used.contains(r))) continue;
                if (order.size() >= MAX_PAGES) throw new IOException();
                order.add(r);
                used.add(r);
            }
        }

        private static Matcher source(String tag) throws IOException {
            Matcher src = SOURCE.matcher(tag);
            if (!src.find()) throw new IOException();
            return src;
        }

        private static String flow(byte[] text, byte[] fdst, int id, byte[] header) throws IOException {
            int start = number(fdst, 12 + 8 * id), end = number(fdst, 16 + 8 * id);
            if (start < 0 || end <= start || end > text.length) throw new IOException();
            return MobiText.decode(Arrays.copyOfRange(text, start, end), header);
        }

        boolean comic() {
            if (used.size() < 8) return false;
            // Ignore chapter titles in HTML heads and CSS. Count visible non-space text.
            int limit = 40 * order.size();
            int pos = 0;
            String skip = null;
            Matcher m = TAG.matcher(main);
            while (true) {
                boolean found = m.find();
                int end = found ? m.start() : main.length();
                if (skip == null) {
                    for (int i = pos; i < end; i++)
                        if (!Character.isWhitespace(main.charAt(i)) && --limit < 0) return false;
                }
                if (!found) return true;
                String tag = m.group(2);
                if (m.group(1).isEmpty()) {
                    if (skip == null && ("head".equalsIgnoreCase(tag) || "style".equalsIgnoreCase(tag)
                            || "script".equalsIgnoreCase(tag))) skip = tag;
                } else if (tag.equalsIgnoreCase(skip)) skip = null;
                pos = m.end();
            }
        }
    }

    private static byte[] record(RandomAccessFile in, long[] table, int index) throws IOException {
        if (index < 0 || index >= table.length - 1) throw new IOException();
        long size = table[index + 1] - table[index];
        if (size < 12 || size > 1024 * 1024) throw new IOException();
        byte[] bytes = new byte[(int) size];
        in.seek(table[index]);
        in.readFully(bytes);
        return bytes;
    }

    private static int shortAt(byte[] b, int p) {
        return ((b[p] & 255) << 8) | (b[p + 1] & 255);
    }

    private static int number(byte[] b, int p) {
        return (shortAt(b, p) << 16) | shortAt(b, p + 2);
    }
}
