package io.github.ifdoco.hdxcomics;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Finds the cover image record without loading or decoding the book. */
public final class MobiCover {
    private static final int PALM_HEADER_BYTES = 78;
    private static final int PALM_RECORD_BYTES = 8;
    private static final int MOBI_HEADER_OFFSET = 16;
    private static final int FIRST_IMAGE_OFFSET = 92;
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final long UINT_MAX = 0xffffffffL;

    private MobiCover() {}

    public static byte[] read(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long size = input.length();
            if (size < PALM_HEADER_BYTES) {
                return null;
            }
            input.seek(60);
            if (input.readInt() != 0x424f4f4b || input.readInt() != 0x4d4f4249) {
                return null; // BOOKMOBI
            }
            input.seek(76);
            int count = input.readUnsignedShort();
            long tableEnd = PALM_HEADER_BYTES + (long) count * PALM_RECORD_BYTES;
            if (count < 2 || tableEnd > size) {
                return null;
            }
            long recordZero = recordOffset(input, 0);
            long recordZeroEnd = recordOffset(input, 1);
            long mobi = recordZero + MOBI_HEADER_OFFSET;
            if (recordZero < tableEnd || recordZeroEnd > size
                    || mobi + FIRST_IMAGE_OFFSET + 4 > recordZeroEnd) {
                return null;
            }
            input.seek(mobi);
            if (input.readInt() != 0x4d4f4249) {
                return null; // MOBI
            }
            long headerLength = readUnsignedInt(input);
            long exth = mobi + headerLength;
            if (headerLength < FIRST_IMAGE_OFFSET + 4 || exth + 12 > recordZeroEnd) {
                return null;
            }
            input.seek(mobi + FIRST_IMAGE_OFFSET);
            long firstImage = readUnsignedInt(input);
            if (firstImage == 0 || firstImage >= count) {
                return null;
            }
            long relativeCover = coverOffset(input, exth, recordZeroEnd);
            long index = firstImage + relativeCover;
            if (relativeCover < 0 || index >= count) {
                return null;
            }
            long image = recordOffset(input, (int) index);
            long next = index + 1 == count ? size : recordOffset(input, (int) index + 1);
            long length = next - image;
            if (image < recordZeroEnd || next > size || length < 12 || length > MAX_IMAGE_BYTES) {
                return null;
            }
            byte[] signature = new byte[12];
            input.seek(image);
            input.readFully(signature);
            if (!isImage(signature)) {
                return null;
            }
            byte[] bytes = new byte[(int) length];
            System.arraycopy(signature, 0, bytes, 0, signature.length);
            input.readFully(bytes, signature.length, bytes.length - signature.length);
            return bytes;
        }
    }

    private static long recordOffset(RandomAccessFile input, int index) throws IOException {
        input.seek(PALM_HEADER_BYTES + (long) index * PALM_RECORD_BYTES);
        return readUnsignedInt(input);
    }

    private static long coverOffset(RandomAccessFile input, long exth, long limit)
            throws IOException {
        input.seek(exth);
        if (input.readInt() != 0x45585448) {
            return -1; // EXTH
        }
        long length = readUnsignedInt(input);
        long count = readUnsignedInt(input);
        long end = exth + length;
        if (length < 12 || end > limit || count > (length - 12) / 8) {
            return -1;
        }
        long position = exth + 12;
        for (long i = 0; i < count; i++) {
            if (position + 8 > end) {
                return -1;
            }
            input.seek(position);
            long type = readUnsignedInt(input);
            long itemLength = readUnsignedInt(input);
            if (itemLength < 8 || position + itemLength > end) {
                return -1;
            }
            if (type == 201 && itemLength == 12) {
                long value = readUnsignedInt(input);
                return value == UINT_MAX ? -1 : value;
            }
            position += itemLength;
        }
        return -1;
    }

    private static long readUnsignedInt(RandomAccessFile input) throws IOException {
        return input.readInt() & UINT_MAX;
    }

    private static boolean isImage(byte[] b) {
        boolean jpeg = b[0] == (byte) 0xff && b[1] == (byte) 0xd8 && b[2] == (byte) 0xff;
        boolean png = b[0] == (byte) 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 13 && b[5] == 10 && b[6] == 26 && b[7] == 10;
        boolean gif = b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                && (b[4] == '7' || b[4] == '9') && b[5] == 'a';
        boolean bmp = b[0] == 'B' && b[1] == 'M';
        boolean webp = b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P';
        return jpeg || png || gif || bmp || webp;
    }
}
