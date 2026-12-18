package io.github.ifdoco.hdxcomics;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;

/** Reads MOBI text records. All offsets into decompressed text refer to bytes. */
final class MobiText {
    private static final int LIMIT = 4 * 1024 * 1024;
    private static final int MAX_PHRASES = 65536;
    private static final int MAX_DEPTH = 32;
    private static final long LOOKAHEAD_MASK = 0xffffffffL;

    private MobiText() {}

    static String read(RandomAccessFile in, long[] offsets, byte[] header) throws IOException {
        return decode(readBytes(in, offsets, header), header);
    }

    static String decode(byte[] bytes, byte[] header) throws IOException {
        int encoding = u32(header, 28);
        if (encoding == 65001) return new String(bytes, Charset.forName("UTF-8"));
        if (encoding == 1252) return new String(bytes, Charset.forName("windows-1252"));
        throw invalid("encoding");
    }

    static byte[] readBytes(RandomAccessFile in, long[] offsets, byte[] header) throws IOException {
        return readBytes(in, offsets, header, 0);
    }

    // A combined MOBI can contain a second, KF8 header and its own relative section numbers.
    static byte[] readBytes(RandomAccessFile in, long[] offsets, byte[] header, int base)
            throws IOException {
        if (u32(header, 16) != 0x4d4f4249 || u16(header, 12) != 0) throw invalid("header");
        int headerLength = u32(header, 20);
        if (headerLength < 24 || (long) headerLength + 16 > header.length) {
            throw invalid("header length");
        }
        int compression = u16(header, 0);
        int length = u32(header, 4);
        int count = u16(header, 8);
        if (length <= 0 || length > LIMIT || count < 1 || base < 0
                || (long) base + count >= offsets.length - 1) {
            throw invalid("text length or record count");
        }
        int flags = headerLength >= 228 ? u16(header, 242) : 0;
        Huff huff = null;
        if (compression == 17480) huff = new Huff(in, offsets, header, base);
        else if (compression != 1 && compression != 2) throw invalid("compression");

        // KF8 can append CSS and SVG flows past the main text length in the PalmDOC header.
        Output out = new Output(LIMIT);
        for (int i = 1; i <= count; i++) {
            if (Thread.currentThread().isInterrupted()) throw invalid("interrupted");
            byte[] data = record(in, offsets, base + i);
            int end = textEnd(data, flags);
            if (huff != null) huff.expand(data, end, out, 0);
            else if (compression == 2) palmDoc(data, end, out);
            else out.add(data, 0, end);
        }
        if (out.size() < length || (u32(header, 36) < 8 && out.size() != length)) {
            throw invalid("decompressed length");
        }
        return out.toByteArray();
    }

    private static int textEnd(byte[] data, int flags) throws IOException {
        int end = data.length;
        for (int extra = flags >>> 1; extra != 0; extra >>>= 1) {
            if ((extra & 1) == 0) continue;
            // Each trailing entry ends with a backwards base-128 integer, including its own size.
            int length = 0;
            boolean ended = false;
            for (int shift = 0; shift <= 21; shift += 7) {
                int position = end - 1 - shift / 7;
                if (position < 0) throw invalid("trailing data");
                int value = data[position] & 255;
                length |= (value & 127) << shift;
                if ((value & 128) != 0) {
                    if (length < shift / 7 + 1 || length > end) throw invalid("trailing size");
                    ended = true;
                    break;
                }
            }
            if (!ended) throw invalid("trailing size");
            end -= length;
        }
        if ((flags & 1) != 0) {
            if (end < 1) throw invalid("text overlap");
            end -= (data[end - 1] & 3) + 1;
            if (end < 0) throw invalid("text overlap");
        }
        return end;
    }

    private static byte[] record(RandomAccessFile in, long[] offsets, int record)
            throws IOException {
        if (record < 0 || record >= offsets.length - 1) throw invalid("record index");
        long start = offsets[record];
        long length = offsets[record + 1] - start;
        if (start < 0 || length < 0 || length > LIMIT) throw invalid("record size");
        byte[] bytes = new byte[(int) length];
        in.seek(start);
        in.readFully(bytes);
        return bytes;
    }

    private static void palmDoc(byte[] data, int end, Output out) throws IOException {
        int start = out.size();
        for (int p = 0; p < end; ) {
            int value = data[p++] & 255;
            if (value >= 1 && value <= 8) {
                if (end - p < value) throw invalid("PalmDOC literal");
                out.add(data, p, value);
                p += value;
            } else if (value < 128) {
                out.add(value);
            } else if (value >= 192) {
                out.add(' ');
                out.add(value ^ 128);
            } else {
                if (p == end) throw invalid("PalmDOC reference");
                int pair = (value << 8) | (data[p++] & 255);
                int distance = (pair & 0x3fff) >>> 3;
                out.repeat(start, distance, (pair & 7) + 3);
            }
        }
    }

    private static final class Output extends ByteArrayOutputStream {
        private final int limit;

        Output(int limit) {
            super(Math.min(limit, 4096));
            this.limit = limit;
        }

        void add(int value) throws IOException {
            if (count == limit) throw invalid("expanded text is too large");
            write(value);
        }

        void add(byte[] bytes, int start, int length) throws IOException {
            if (length > limit - count) throw invalid("expanded text is too large");
            write(bytes, start, length);
        }

        void repeat(int start, int distance, int length) throws IOException {
            if (distance < 1 || distance > count - start) throw invalid("PalmDOC distance");
            while (length-- > 0) add(buf[count - distance]);
        }
    }

    private static final class Phrase {
        final byte[] data;
        final boolean literal;
        boolean expanding;
        byte[] expanded;

        Phrase(byte[] data, boolean literal) {
            this.data = data;
            this.literal = literal;
        }
    }

    private static final class Huff {
        private final int[] lengths = new int[256];
        private final boolean[] terminal = new boolean[256];
        private final long[] prefixMax = new long[256];
        private final long[] minCode = new long[33];
        private final long[] maxCode = new long[33];
        private final Phrase[] dictionary;
        private int storedExpansion;

        Huff(RandomAccessFile in, long[] offsets, byte[] header, int base) throws IOException {
            int first = u32(header, 112);
            int records = u32(header, 116);
            if (u32(header, 20) < 104 || first <= 0 || records < 2
                    || (long) base + first + records > offsets.length - 1) {
                throw invalid("HUFF records");
            }
            byte[] huff = record(in, offsets, base + first);
            if (u32(huff, 0) != 0x48554646 || u32(huff, 4) != 24) throw invalid("HUFF header");
            int prefixTable = u32(huff, 8);
            int extendedTable = u32(huff, 12);
            if (prefixTable < 24 || prefixTable > huff.length - 1024
                    || extendedTable < 24 || extendedTable > huff.length - 256) {
                throw invalid("HUFF tables");
            }
            for (int i = 0; i < lengths.length; i++) {
                int entry = u32(huff, prefixTable + i * 4);
                int bits = entry & 31;
                terminal[i] = (entry & 128) != 0;
                if (bits == 0 || (bits <= 8 && !terminal[i])) throw invalid("HUFF prefix");
                lengths[i] = bits;
                prefixMax[i] = upperCode(entry >>> 8, bits);
            }
            for (int bits = 1; bits <= 32; bits++) {
                int at = extendedTable + (bits - 1) * 8;
                minCode[bits] = (u32(huff, at) & LOOKAHEAD_MASK) << (32 - bits);
                maxCode[bits] = upperCode(u32(huff, at + 4) & LOOKAHEAD_MASK, bits);
            }

            byte[] cdic = record(in, offsets, base + first + 1);
            int phrases = u32(cdic, 8);
            int dictionaryBits = u32(cdic, 12);
            if (phrases < 1 || phrases > MAX_PHRASES || dictionaryBits < 1 || dictionaryBits > 16) {
                throw invalid("CDIC dictionary size");
            }
            int perRecord = 1 << dictionaryBits;
            if (records - 1 != (phrases + perRecord - 1) / perRecord) {
                throw invalid("CDIC record count");
            }
            dictionary = new Phrase[phrases];
            int filled = 0;
            int stored = 0;
            for (int i = 1; i < records; i++) {
                if (i > 1) cdic = record(in, offsets, base + first + i);
                if (u32(cdic, 0) != 0x43444943 || u32(cdic, 4) != 16
                        || u32(cdic, 8) != phrases || u32(cdic, 12) != dictionaryBits) {
                    throw invalid("CDIC header");
                }
                int count = Math.min(phrases - filled, perRecord);
                int tableEnd = 16 + count * 2;
                if (tableEnd > cdic.length) throw invalid("CDIC offsets");
                for (int j = 0; j < count; j++) {
                    int at = 16 + u16(cdic, 16 + j * 2);
                    if (at < tableEnd) throw invalid("CDIC phrase offset");
                    int entry = u16(cdic, at);
                    int length = entry & 0x7fff;
                    if (length < 1 || length > cdic.length - at - 2 || length > LIMIT - stored) {
                        throw invalid("CDIC phrase size");
                    }
                    byte[] bytes = new byte[length];
                    System.arraycopy(cdic, at + 2, bytes, 0, length);
                    dictionary[filled++] = new Phrase(bytes, (entry & 0x8000) != 0);
                    stored += length;
                }
            }
        }

        void expand(byte[] bytes, int end, Output out, int depth) throws IOException {
            if (depth > MAX_DEPTH) throw invalid("HUFF dictionary depth");
            int bit = 0;
            int bitEnd = end * 8;
            while (bit < bitEnd) {
                long next = 0;
                int start = bit >>> 3;
                int shift = bit & 7;
                for (int i = 0; i < 5; i++) {
                    next <<= 8;
                    if (start + i < end) next |= bytes[start + i] & 255;
                }
                long code = (next >>> (8 - shift)) & LOOKAHEAD_MASK;
                int prefix = (int) (code >>> 24);
                int bits = lengths[prefix];
                long max = prefixMax[prefix];
                if (!terminal[prefix]) {
                    while (bits < 32 && code < minCode[bits]) bits++;
                    if (code < minCode[bits]) throw invalid("HUFF code length");
                    max = maxCode[bits];
                }
                if (bits > bitEnd - bit) {
                    if (bitEnd - bit > 7) throw invalid("truncated HUFF code");
                    break;
                }
                if (max < code || max > LOOKAHEAD_MASK) throw invalid("HUFF code");
                long index = (max - code) >>> (32 - bits);
                if (index >= dictionary.length) throw invalid("HUFF phrase index");
                emit(dictionary[(int) index], out, depth);
                bit += bits;
            }
        }

        private void emit(Phrase phrase, Output out, int depth) throws IOException {
            if (phrase.literal) {
                out.add(phrase.data, 0, phrase.data.length);
            } else if (phrase.expanded != null) {
                out.add(phrase.expanded, 0, phrase.expanded.length);
            } else {
                if (phrase.expanding) throw invalid("cyclic HUFF dictionary");
                phrase.expanding = true;
                int remaining = out.limit - out.size();
                Output expansion = new Output(remaining);
                expand(phrase.data, phrase.data.length, expansion, depth + 1);
                phrase.expanding = false;
                byte[] bytes = expansion.toByteArray();
                if (bytes.length == 0) throw invalid("empty HUFF expansion");
                if (bytes.length <= LIMIT - storedExpansion) {
                    phrase.expanded = bytes;
                    storedExpansion += bytes.length;
                }
                out.add(bytes, 0, bytes.length);
            }
        }

        private static long upperCode(long code, int bits) {
            return ((code + 1) << (32 - bits)) - 1;
        }
    }

    private static int u16(byte[] bytes, int at) throws IOException {
        if (at < 0 || at > bytes.length - 2) throw invalid("short field");
        return ((bytes[at] & 255) << 8) | (bytes[at + 1] & 255);
    }

    private static int u32(byte[] bytes, int at) throws IOException {
        return (u16(bytes, at) << 16) | u16(bytes, at + 2);
    }

    private static IOException invalid(String reason) {
        return new IOException("Cannot read MOBI text (" + reason + ")");
    }
}
