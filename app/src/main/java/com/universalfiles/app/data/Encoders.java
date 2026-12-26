package com.universalfiles.app.data;

import java.io.IOException;
import java.io.OutputStream;

/** Formats Android can't write itself. Pixels are opaque or ARGB ints. */
public final class Encoders {
    private static void le(OutputStream o, int v, int n) throws IOException {
        for (int i = 0; i < n; i++) o.write(v >>> (8 * i));
    }

    public static void bmp(int[] p, int w, int h, OutputStream o) throws IOException {
        int pad = (4 - w * 3 % 4) % 4, size = (w * 3 + pad) * h;
        o.write('B'); o.write('M');
        for (int v : new int[]{54 + size, 0, 54, 40, w, h}) le(o, v, 4);
        le(o, 1, 2); le(o, 24, 2);
        for (int v : new int[]{0, size, 2835, 2835, 0, 0}) le(o, v, 4);
        for (int y = h - 1; y >= 0; y--) {
            for (int x = 0; x < w; x++) le(o, p[y * w + x], 3);
            le(o, 0, pad);
        }
    }

    public static void tiff(int[] p, int w, int h, OutputStream o) throws IOException {
        int n = w * h * 4, ifd = 8 + n;
        o.write('I'); o.write('I'); le(o, 42, 2); le(o, ifd, 4);
        for (int c : p) { o.write(c >> 16); o.write(c >> 8); o.write(c); o.write(c >>> 24); }
        int[][] tags = {{256, 4, 1, w}, {257, 4, 1, h}, {258, 3, 4, ifd + 126}, {259, 3, 1, 1}, {262, 3, 1, 2},
                {273, 4, 1, 8}, {277, 3, 1, 4}, {278, 4, 1, h}, {279, 4, 1, n}, {338, 3, 1, 2}};
        le(o, tags.length, 2);
        for (int[] t : tags) { le(o, t[0], 2); le(o, t[1], 2); le(o, t[2], 4); le(o, t[3], 4); }
        le(o, 0, 4);
        for (int i = 0; i < 4; i++) le(o, 8, 2);
    }

    /** 256-colour GIF with dithering; simple LZW stream (valid, not size-optimised). */
    public static void gif(int[] p, int w, int h, OutputStream o) throws IOException {
        for (char c : "GIF89a".toCharArray()) o.write(c);
        le(o, w, 2); le(o, h, 2); o.write(0xF7); le(o, 0, 2);
        for (int i = 0; i < 256; i++) {
            o.write((i >> 5) * 255 / 7); o.write(((i >> 2) & 7) * 255 / 7); o.write((i & 3) * 85);
        }
        o.write(0x2C); le(o, 0, 4); le(o, w, 2); le(o, h, 2); o.write(0); o.write(8);
        Bits b = new Bits(o);
        int[][] cur = new int[3][w + 2], next = new int[3][w + 2];
        int[] max = {7, 7, 3}, shift = {5, 2, 0};
        int since = 0;
        b.put(256);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = p[y * w + x], idx = 0;
                for (int k = 0; k < 3; k++) {
                    int v = Math.max(0, Math.min(255, ((c >> (16 - 8 * k)) & 255) + cur[k][x + 1] / 16));
                    int q = (v * max[k] + 127) / 255, e = v - q * 255 / max[k];
                    idx |= q << shift[k];
                    cur[k][x + 2] += e * 7; next[k][x] += e * 3; next[k][x + 1] += e * 5; next[k][x + 2] += e;
                }
                b.put(idx);
                if (++since == 250) { b.put(256); since = 0; }
            }
            int[][] t = cur; cur = next; next = t;
            for (int[] r : next) java.util.Arrays.fill(r, 0);
        }
        b.put(257);
        b.end();
        o.write(0x3B);
    }

    private static final class Bits {
        final OutputStream o; final byte[] block = new byte[255]; int acc, bits, len;
        Bits(OutputStream o) { this.o = o; }
        void put(int code) throws IOException {
            acc |= code << bits; bits += 9;
            while (bits >= 8) { add(acc); acc >>>= 8; bits -= 8; }
        }
        void add(int v) throws IOException {
            block[len++] = (byte) v;
            if (len == 255) flush();
        }
        void flush() throws IOException {
            if (len > 0) { o.write(len); o.write(block, 0, len); len = 0; }
        }
        void end() throws IOException {
            if (bits > 0) add(acc);
            flush(); o.write(0);
        }
    }
}
