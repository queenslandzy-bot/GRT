package dev.apfworkbench;

/**
 * Codec tekstur VuTextureAsset (hasil analisis Assets.apf).
 *
 * Header 42 byte: u16 versi, 5 x u32 (flag), u32 format @22, u32 lebar @26, u32 tinggi @30,
 * u32 jumlah level mip @34, u32 ukuran data @38. Data level mip (terbesar dulu) mulai @42.
 * Format: 1 = 8 bit/piksel, 3 = 2 kanal 8 bit bertanda (RG), 5 = RGBA8, 16 = ETC1, 35 = ETC2 RGB + alpha 1 bit (punch-through), 36 = ETC2 RGBA (EAC).
 * Piksel dalam array ARGB (format android.graphics.Color).
 */
public final class TextureCodec {
    public static final int HEADER = 42;
    public static final int F_8 = 1, F_16 = 3, F_RGBA8 = 5, F_ETC1 = 16, F_ETC2_A1 = 35, F_ETC2_RGBA = 36;

    public static final class Decoded {
        public int width, height, format, levels;
        public int[] argb;
    }

    private TextureCodec() {}

    private static int u32(byte[] b, int o) {
        return (b[o] & 255) | ((b[o + 1] & 255) << 8) | ((b[o + 2] & 255) << 16) | ((b[o + 3] & 255) << 24);
    }

    private static void put32(byte[] b, int o, int v) {
        b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24);
    }

    public static boolean supported(byte[] a) {
        if (a == null || a.length < HEADER) return false;
        int f = u32(a, 22);
        return f == F_8 || f == F_16 || f == F_RGBA8 || f == F_ETC1 || f == F_ETC2_A1 || f == F_ETC2_RGBA;
    }

    public static int format(byte[] a) { return u32(a, 22); }
    public static int width(byte[] a) { return u32(a, 26); }
    public static int height(byte[] a) { return u32(a, 30); }

    static int levelSize(int fmt, int w, int h) {
        switch (fmt) {
            case F_8: return w * h;
            case F_16: return w * h * 2;
            case F_RGBA8: return w * h * 4;
            case F_ETC1: case F_ETC2_A1: return ((w + 3) / 4) * ((h + 3) / 4) * 8;
            case F_ETC2_RGBA: return ((w + 3) / 4) * ((h + 3) / 4) * 16;
            default: throw new IllegalArgumentException("format tekstur tidak didukung: " + fmt);
        }
    }

    // ------------------------------------------------------------------ decode

    public static Decoded decode(byte[] a) {
        if (!supported(a)) throw new IllegalArgumentException("format tekstur tidak didukung");
        Decoded d = new Decoded();
        d.format = u32(a, 22); d.width = u32(a, 26); d.height = u32(a, 30); d.levels = u32(a, 34);
        int w = d.width, h = d.height;
        if (w <= 0 || h <= 0 || w > 16384 || h > 16384) throw new IllegalArgumentException("ukuran tekstur tidak valid");
        if (a.length < HEADER + levelSize(d.format, w, h)) throw new IllegalArgumentException("data tekstur terpotong");
        int[] out = new int[w * h];
        int o = HEADER;
        switch (d.format) {
            case F_8:
                for (int i = 0; i < w * h; i++) { int v = a[o + i] & 255; out[i] = 0xff000000 | (v << 16) | (v << 8) | v; }
                break;
            case F_16:
                // 2 kanal 8 bit BERTANDA (normal map): netral 0 -> 128 di PNG, B diisi 255
                for (int i = 0; i < w * h; i++) {
                    int r = a[o + i * 2] + 128, g = a[o + i * 2 + 1] + 128;
                    out[i] = 0xff000000 | (r << 16) | (g << 8) | 255;
                }
                break;
            case F_RGBA8:
                for (int i = 0; i < w * h; i++) {
                    int p = o + i * 4;
                    out[i] = ((a[p + 3] & 255) << 24) | ((a[p] & 255) << 16) | ((a[p + 1] & 255) << 8) | (a[p + 2] & 255);
                }
                break;
            default:
                decodeEtc(a, o, w, h, d.format == F_ETC2_RGBA, d.format == F_ETC2_A1, out);
        }
        d.argb = out;
        return d;
    }

    private static final int[][] ETC_TABLE = {
        {2, 8, -2, -8}, {5, 17, -5, -17}, {9, 29, -9, -29}, {13, 42, -13, -42},
        {18, 60, -18, -60}, {24, 80, -24, -80}, {33, 106, -33, -106}, {47, 183, -47, -183}};
    private static final int[] DIST = {3, 6, 11, 16, 23, 32, 41, 64};
    private static final int[][] EAC_TABLE = {
        {-3, -6, -9, -15, 2, 5, 8, 14}, {-3, -7, -10, -13, 2, 6, 9, 12},
        {-2, -5, -8, -13, 1, 4, 7, 12}, {-2, -4, -6, -13, 1, 3, 5, 12},
        {-3, -6, -8, -12, 2, 5, 7, 11}, {-3, -7, -9, -11, 2, 6, 8, 10},
        {-4, -7, -8, -11, 3, 6, 7, 10}, {-3, -5, -8, -11, 2, 4, 7, 10},
        {-2, -6, -8, -10, 1, 5, 7, 9}, {-2, -5, -8, -10, 1, 4, 7, 9},
        {-2, -4, -8, -10, 1, 3, 7, 9}, {-2, -5, -7, -10, 1, 4, 6, 9},
        {-3, -4, -7, -10, 2, 3, 6, 9}, {-1, -2, -3, -10, 0, 1, 2, 9},
        {-4, -6, -8, -9, 3, 5, 7, 8}, {-3, -5, -7, -9, 2, 4, 6, 8}};

    private static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
    private static int rgb(int r, int g, int b) { return 0xff000000 | (clamp(r) << 16) | (clamp(g) << 8) | clamp(b); }
    private static int ex4(int v) { return (v << 4) | v; }
    private static int ex5(int v) { return (v << 3) | (v >> 2); }
    private static int ex6(int v) { return (v << 2) | (v >> 4); }
    private static int ex7(int v) { return (v << 1) | (v >> 6); }

    private static void decodeEtc(byte[] d, int off, int w, int h, boolean alpha, boolean a1, int[] out) {
        int bw = (w + 3) / 4, bh = (h + 3) / 4, bs = alpha ? 16 : 8;
        int[] blk = new int[16];
        int[] al = new int[16];
        for (int by = 0; by < bh; by++) {
            for (int bx = 0; bx < bw; bx++) {
                int p = off + (by * bw + bx) * bs;
                if (alpha) { decodeEac(d, p, al); p += 8; }
                decodeEtc2Rgb(d, p, blk, a1);
                for (int y = 0; y < 4; y++) {
                    int py = by * 4 + y;
                    if (py >= h) break;
                    for (int x = 0; x < 4; x++) {
                        int px = bx * 4 + x;
                        if (px >= w) break;
                        int c = blk[y * 4 + x];
                        out[py * w + px] = a1 ? c : (alpha ? ((al[y * 4 + x] << 24) | (c & 0xffffff)) : (0xff000000 | (c & 0xffffff)));
                    }
                }
            }
        }
    }

    private static void decodeEac(byte[] d, int p, int[] out) {
        int base = d[p] & 255;
        int mul = (d[p + 1] & 255) >> 4;
        int tab = d[p + 1] & 15;
        if (mul == 0) mul = 1;
        long bits = 0;
        for (int i = 2; i < 8; i++) bits = (bits << 8) | (d[p + i] & 255);
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 4; y++) {
                int pi = x * 4 + y;
                int idx = (int) ((bits >> (45 - 3 * pi)) & 7);
                out[y * 4 + x] = clamp(base + EAC_TABLE[tab][idx] * mul);
            }
        }
    }

    private static final int[][] A1_TABLE = {
        {0, 8, 0, -8}, {0, 17, 0, -17}, {0, 29, 0, -29}, {0, 42, 0, -42},
        {0, 60, 0, -60}, {0, 80, 0, -80}, {0, 106, 0, -106}, {0, 183, 0, -183}};

    private static void decodeEtc2Rgb(byte[] d, int p, int[] out, boolean a1) {
        int b0 = d[p] & 255, b1 = d[p + 1] & 255, b2 = d[p + 2] & 255, b3 = d[p + 3] & 255;
        int lo = ((d[p + 4] & 255) << 24) | ((d[p + 5] & 255) << 16) | ((d[p + 6] & 255) << 8) | (d[p + 7] & 255);
        // Mode A1: bit 33 = "opaque"; mode individual tidak ada, selalu differential.
        boolean opaque = !a1 || (b3 & 2) != 0;
        boolean diff = a1 || (b3 & 2) != 0;
        boolean flip = (b3 & 1) != 0;
        int t1 = (b3 >> 5) & 7, t2 = (b3 >> 2) & 7;
        int r1, g1, bl1, r2, g2, bl2;
        if (diff) {
            int r = b0 >> 3, dr = b0 & 7; if (dr >= 4) dr -= 8;
            int g = b1 >> 3, dg = b1 & 7; if (dg >= 4) dg -= 8;
            int b = b2 >> 3, db = b2 & 7; if (db >= 4) db -= 8;
            int rr = r + dr, gg = g + dg, bb = b + db;
            if (rr < 0 || rr > 31) { decodeT(b0, b1, b2, b3, lo, out, opaque); return; }
            if (gg < 0 || gg > 31) { decodeH(b0, b1, b2, b3, lo, out, opaque); return; }
            if (bb < 0 || bb > 31) { decodePlanar(d, p, out); return; }
            r1 = ex5(r); g1 = ex5(g); bl1 = ex5(b);
            r2 = ex5(rr); g2 = ex5(gg); bl2 = ex5(bb);
        } else {
            r1 = ex4(b0 >> 4); r2 = ex4(b0 & 15);
            g1 = ex4(b1 >> 4); g2 = ex4(b1 & 15);
            bl1 = ex4(b2 >> 4); bl2 = ex4(b2 & 15);
        }
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 4; y++) {
                int pi = x * 4 + y;
                int idx = (((lo >> (16 + pi)) & 1) << 1) | ((lo >> pi) & 1);
                if (!opaque && idx == 2) { out[y * 4 + x] = 0; continue; }
                boolean sub2 = flip ? (y >= 2) : (x >= 2);
                int m = (opaque ? ETC_TABLE : A1_TABLE)[sub2 ? t2 : t1][idx];
                out[y * 4 + x] = sub2 ? rgb(r2 + m, g2 + m, bl2 + m) : rgb(r1 + m, g1 + m, bl1 + m);
            }
        }
    }

    private static void paint(int[] pal, int lo, int[] out, boolean opaque) {
        for (int x = 0; x < 4; x++) {
            for (int y = 0; y < 4; y++) {
                int pi = x * 4 + y;
                int idx = (((lo >> (16 + pi)) & 1) << 1) | ((lo >> pi) & 1);
                out[y * 4 + x] = (!opaque && idx == 2) ? 0 : pal[idx];
            }
        }
    }

    private static void decodeT(int b0, int b1, int b2, int b3, int lo, int[] out, boolean opaque) {
        int r1 = ((b0 >> 3) & 3) << 2 | (b0 & 3);
        int g1 = b1 >> 4, bl1 = b1 & 15;
        int r2 = b2 >> 4, g2 = b2 & 15, bl2 = b3 >> 4;
        int d = DIST[(((b3 >> 2) & 3) << 1) | (b3 & 1)];
        int c1r = ex4(r1), c1g = ex4(g1), c1b = ex4(bl1);
        int c2r = ex4(r2), c2g = ex4(g2), c2b = ex4(bl2);
        int[] pal = {rgb(c1r, c1g, c1b), rgb(c2r + d, c2g + d, c2b + d), rgb(c2r, c2g, c2b), rgb(c2r - d, c2g - d, c2b - d)};
        paint(pal, lo, out, opaque);
    }

    private static void decodeH(int b0, int b1, int b2, int b3, int lo, int[] out, boolean opaque) {
        int r1 = (b0 & 0x78) >> 3;
        int g1 = ((b0 & 7) << 1) | ((b1 & 0x10) >> 4);
        int bl1 = (b1 & 8) | ((b1 & 3) << 1) | ((b2 & 0x80) >> 7);
        int r2 = (b2 & 0x78) >> 3;
        int g2 = ((b2 & 7) << 1) | ((b3 & 0x80) >> 7);
        int bl2 = (b3 & 0x78) >> 3;
        int di = (b3 & 4) | ((b3 & 1) << 1);
        if (((r1 << 8) | (g1 << 4) | bl1) >= ((r2 << 8) | (g2 << 4) | bl2)) di |= 1;
        int dd = DIST[di];
        int c1r = ex4(r1), c1g = ex4(g1), c1b = ex4(bl1);
        int c2r = ex4(r2), c2g = ex4(g2), c2b = ex4(bl2);
        int[] pal = {rgb(c1r + dd, c1g + dd, c1b + dd), rgb(c1r - dd, c1g - dd, c1b - dd),
                rgb(c2r + dd, c2g + dd, c2b + dd), rgb(c2r - dd, c2g - dd, c2b - dd)};
        paint(pal, lo, out, opaque);
    }

    private static void decodePlanar(byte[] d, int p, int[] out) {
        int[] b = new int[8];
        for (int i = 0; i < 8; i++) b[i] = d[p + i] & 255;
        int ro = (b[0] & 0x7e) >> 1;
        int go = ((b[0] & 1) << 6) | ((b[1] & 0x7e) >> 1);
        int bo = ((b[1] & 1) << 5) | (b[2] & 0x18) | ((b[2] & 3) << 1) | ((b[3] & 0x80) >> 7);
        int rh = ((b[3] & 0x7c) >> 1) | (b[3] & 1);
        int gh = (b[4] & 0xfe) >> 1;
        int bh = ((b[4] & 1) << 5) | ((b[5] & 0xf8) >> 3);
        int rv = ((b[5] & 7) << 3) | ((b[6] & 0xe0) >> 5);
        int gv = ((b[6] & 0x1f) << 2) | ((b[7] & 0xc0) >> 6);
        int bv = b[7] & 0x3f;
        ro = ex6(ro); go = ex7(go); bo = ex6(bo);
        rh = ex6(rh); gh = ex7(gh); bh = ex6(bh);
        rv = ex6(rv); gv = ex7(gv); bv = ex6(bv);
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                out[y * 4 + x] = rgb((x * (rh - ro) + y * (rv - ro) + 4 * ro + 2) >> 2,
                        (x * (gh - go) + y * (gv - go) + 4 * go + 2) >> 2,
                        (x * (bh - bo) + y * (bv - bo) + 4 * bo + 2) >> 2);
            }
        }
    }

    // ------------------------------------------------------------------ encode

    /**
     * Encode ARGB (ukuran harus sama dengan tekstur asli) menjadi data VuTextureAsset baru,
     * dengan header dan jumlah level mip yang sama seperti [original].
     */
    public static byte[] encode(byte[] original, int[] argb, int width, int height) {
        if (!supported(original)) throw new IllegalArgumentException("format tekstur tidak didukung");
        int fmt = u32(original, 22), w = u32(original, 26), h = u32(original, 30), levels = u32(original, 34);
        if (width != w || height != h) throw new IllegalArgumentException("ukuran harus " + w + "x" + height);
        int total = 0, lw = w, lh = h;
        for (int i = 0; i < levels; i++) { total += levelSize(fmt, lw, lh); lw = Math.max(1, lw >> 1); lh = Math.max(1, lh >> 1); }
        byte[] out = new byte[HEADER + total];
        System.arraycopy(original, 0, out, 0, HEADER);
        put32(out, 38, total);
        int o = HEADER;
        int[] cur = argb;
        lw = w; lh = h;
        for (int i = 0; i < levels; i++) {
            encodeLevel(fmt, cur, lw, lh, out, o);
            o += levelSize(fmt, lw, lh);
            int nw = Math.max(1, lw >> 1), nh = Math.max(1, lh >> 1);
            if (i + 1 < levels) cur = downsample(cur, lw, lh, nw, nh);
            lw = nw; lh = nh;
        }
        return out;
    }

    private static int[] downsample(int[] s, int w, int h, int nw, int nh) {
        int[] d = new int[nw * nh];
        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                int x0 = Math.min(w - 1, x * 2), x1 = Math.min(w - 1, x * 2 + 1);
                int y0 = Math.min(h - 1, y * 2), y1 = Math.min(h - 1, y * 2 + 1);
                int c0 = s[y0 * w + x0], c1 = s[y0 * w + x1], c2 = s[y1 * w + x0], c3 = s[y1 * w + x1];
                int a = (((c0 >>> 24) + (c1 >>> 24) + (c2 >>> 24) + (c3 >>> 24)) + 2) >> 2;
                int r = ((((c0 >> 16) & 255) + ((c1 >> 16) & 255) + ((c2 >> 16) & 255) + ((c3 >> 16) & 255)) + 2) >> 2;
                int g = ((((c0 >> 8) & 255) + ((c1 >> 8) & 255) + ((c2 >> 8) & 255) + ((c3 >> 8) & 255)) + 2) >> 2;
                int b = (((c0 & 255) + (c1 & 255) + (c2 & 255) + (c3 & 255)) + 2) >> 2;
                d[y * nw + x] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
        return d;
    }

    private static void encodeLevel(int fmt, int[] px, int w, int h, byte[] out, int o) {
        switch (fmt) {
            case F_8:
                for (int i = 0; i < w * h; i++) {
                    int c = px[i];
                    out[o + i] = (byte) ((((c >> 16) & 255) * 299 + ((c >> 8) & 255) * 587 + (c & 255) * 114) / 1000);
                }
                return;
            case F_16:
                for (int i = 0; i < w * h; i++) {
                    out[o + i * 2] = (byte) (((px[i] >> 16) & 255) - 128);
                    out[o + i * 2 + 1] = (byte) (((px[i] >> 8) & 255) - 128);
                }
                return;
            case F_RGBA8:
                for (int i = 0; i < w * h; i++) {
                    int c = px[i], p = o + i * 4;
                    out[p] = (byte) (c >> 16); out[p + 1] = (byte) (c >> 8); out[p + 2] = (byte) c; out[p + 3] = (byte) (c >>> 24);
                }
                return;
            default:
                break;
        }
        boolean alpha = fmt == F_ETC2_RGBA, a1 = fmt == F_ETC2_A1;
        int bw = (w + 3) / 4, bh = (h + 3) / 4, bs = alpha ? 16 : 8;
        int[] blk = new int[16];
        int[] al = new int[16];
        for (int by = 0; by < bh; by++) {
            for (int bx = 0; bx < bw; bx++) {
                for (int y = 0; y < 4; y++) {
                    for (int x = 0; x < 4; x++) {
                        int sx = Math.min(w - 1, bx * 4 + x), sy = Math.min(h - 1, by * 4 + y);
                        int c = px[sy * w + sx];
                        blk[y * 4 + x] = c; al[y * 4 + x] = c >>> 24;
                    }
                }
                int p = o + (by * bw + bx) * bs;
                if (alpha) { encodeEac(al, out, p); p += 8; }
                encodeEtcBlock(blk, out, p, a1);
            }
        }
    }

    private static void encodeEac(int[] a, byte[] out, int o) {
        int mn = 255, mx = 0;
        for (int v : a) { if (v < mn) mn = v; if (v > mx) mx = v; }
        long bestBits = 0; int bestErr = Integer.MAX_VALUE, bestBase = mn, bestMul = 1, bestTab = 13;
        if (mn == mx) {
            for (int p = 0; p < 16; p++) bestBits |= 4L << (45 - 3 * p);
            bestBase = mn; bestMul = 1; bestTab = 13;
        } else {
            int range = mx - mn;
            for (int t = 0; t < 16; t++) {
                int[] tb = EAC_TABLE[t];
                int span = tb[7] - tb[0];
                int m0 = Math.round((float) range / span);
                for (int m = Math.max(1, m0 - 1); m <= Math.min(15, m0 + 1); m++) {
                    int centerMod = (tb[0] + tb[7]) * m / 2;
                    for (int dBase = -1; dBase <= 1; dBase++) {
                        int base = clamp((mn + mx) / 2 - centerMod + dBase * 2);
                        int err = 0; long bits = 0;
                        for (int p = 0; p < 16; p++) {
                            int x = p >> 2, y = p & 3;
                            int v = a[y * 4 + x], be = Integer.MAX_VALUE, bi = 0;
                            for (int i = 0; i < 8; i++) {
                                int e = v - clamp(base + tb[i] * m);
                                e *= e;
                                if (e < be) { be = e; bi = i; }
                            }
                            err += be; bits |= (long) bi << (45 - 3 * p);
                        }
                        if (err < bestErr) { bestErr = err; bestBits = bits; bestBase = base; bestMul = m; bestTab = t; }
                    }
                }
            }
        }
        out[o] = (byte) bestBase;
        out[o + 1] = (byte) ((bestMul << 4) | bestTab);
        for (int i = 0; i < 6; i++) out[o + 2 + i] = (byte) (bestBits >> (40 - 8 * i));
    }

    private static final class Sub { int err; int table; int[] idx = new int[8]; }

    /** Cari tabel + indeks terbaik untuk 8 piksel dengan warna dasar tertentu. */
    private static void evalSub(int[] r, int[] g, int[] b, boolean[] tr, boolean a1t, int br, int bg, int bb, Sub s) {
        int[][] tab = a1t ? A1_TABLE : ETC_TABLE;
        s.err = Integer.MAX_VALUE;
        int[] tmp = new int[8];
        for (int t = 0; t < 8; t++) {
            int[] tb = tab[t];
            int total = 0;
            for (int i = 0; i < 8; i++) {
                if (tr[i]) { tmp[i] = 2; continue; }
                int be = Integer.MAX_VALUE, bi = 0;
                for (int k = 0; k < 4; k++) {
                    if (a1t && k == 2) continue;
                    int m = tb[k];
                    int dr = r[i] - clamp(br + m), dg = g[i] - clamp(bg + m), db = b[i] - clamp(bb + m);
                    int e = dr * dr + dg * dg + db * db;
                    if (e < be) { be = e; bi = k; }
                }
                total += be; tmp[i] = bi;
                if (total >= s.err) break;
            }
            if (total < s.err) { s.err = total; s.table = t; System.arraycopy(tmp, 0, s.idx, 0, 8); }
        }
    }

    private static int q(int avg, int max) { return Math.min(max, Math.max(0, (avg * max + 127) / 255)); }

    private static void encodeEtcBlock(int[] px, byte[] out, int o, boolean a1) {
        boolean anyTrans = false;
        if (a1) for (int c : px) if ((c >>> 24) < 128) { anyTrans = true; break; }
        long bestErr = Long.MAX_VALUE;
        byte[] best = new byte[8];
        Sub s1 = new Sub(), s2 = new Sub();
        int[][] ch = new int[6][8];
        boolean[][] tr = new boolean[2][8];
        for (int flip = 0; flip < 2; flip++) {
            int[] pos = new int[16];
            int[] c0 = new int[8], c1 = new int[8];
            int n0 = 0, n1 = 0;
            for (int y = 0; y < 4; y++) {
                for (int x = 0; x < 4; x++) {
                    boolean sub2 = flip == 1 ? (y >= 2) : (x >= 2);
                    int c = px[y * 4 + x];
                    if (sub2) { pos[y * 4 + x] = 8 + n1; c1[n1++] = c; } else { pos[y * 4 + x] = n0; c0[n0++] = c; }
                }
            }
            long[] sum = new long[6]; int[] cnt = new int[2];
            for (int i = 0; i < 8; i++) {
                ch[0][i] = (c0[i] >> 16) & 255; ch[1][i] = (c0[i] >> 8) & 255; ch[2][i] = c0[i] & 255;
                ch[3][i] = (c1[i] >> 16) & 255; ch[4][i] = (c1[i] >> 8) & 255; ch[5][i] = c1[i] & 255;
                tr[0][i] = a1 && (c0[i] >>> 24) < 128;
                tr[1][i] = a1 && (c1[i] >>> 24) < 128;
                if (!tr[0][i]) { cnt[0]++; sum[0] += ch[0][i]; sum[1] += ch[1][i]; sum[2] += ch[2][i]; }
                if (!tr[1][i]) { cnt[1]++; sum[3] += ch[3][i]; sum[4] += ch[4][i]; sum[5] += ch[5][i]; }
            }
            int[] avg = new int[6];
            for (int i = 0; i < 6; i++) { int n = cnt[i / 3]; avg[i] = n == 0 ? 0 : (int) ((sum[i] + n / 2) / n); }
            for (int mode = a1 ? 1 : 0; mode < 2; mode++) { // 0 = individual (4 bit), 1 = differential (5 bit)
                int[] qa = new int[6];
                int[] base = new int[6];
                if (mode == 0) {
                    for (int i = 0; i < 6; i++) { qa[i] = q(avg[i], 15); base[i] = ex4(qa[i]); }
                } else {
                    for (int i = 0; i < 3; i++) {
                        qa[i] = q(avg[i], 31);
                        int q2 = q(avg[i + 3], 31);
                        qa[i + 3] = Math.max(qa[i] - 4, Math.min(qa[i] + 3, q2));
                        base[i] = ex5(qa[i]); base[i + 3] = ex5(qa[i + 3]);
                    }
                }
                boolean a1t = a1 && anyTrans;
                evalSub(ch[0], ch[1], ch[2], tr[0], a1t, base[0], base[1], base[2], s1);
                evalSub(ch[3], ch[4], ch[5], tr[1], a1t, base[3], base[4], base[5], s2);
                long err = (long) s1.err + s2.err;
                if (err >= bestErr) continue;
                bestErr = err;
                int b0, b1, b2;
                if (mode == 0) {
                    b0 = (qa[0] << 4) | qa[3]; b1 = (qa[1] << 4) | qa[4]; b2 = (qa[2] << 4) | qa[5];
                } else {
                    b0 = (qa[0] << 3) | ((qa[3] - qa[0]) & 7);
                    b1 = (qa[1] << 3) | ((qa[4] - qa[1]) & 7);
                    b2 = (qa[2] << 3) | ((qa[5] - qa[2]) & 7);
                }
                int bit33 = a1t ? 0 : mode; // A1: bit 33 = opaque
                int b3 = (s1.table << 5) | (s2.table << 2) | (bit33 << 1) | flip;
                int msb = 0, lsb = 0;
                for (int y = 0; y < 4; y++) {
                    for (int x = 0; x < 4; x++) {
                        int pp = pos[y * 4 + x];
                        int idx = pp < 8 ? s1.idx[pp] : s2.idx[pp - 8];
                        int pi = x * 4 + y;
                        msb |= ((idx >> 1) & 1) << pi; lsb |= (idx & 1) << pi;
                    }
                }
                best[0] = (byte) b0; best[1] = (byte) b1; best[2] = (byte) b2; best[3] = (byte) b3;
                best[4] = (byte) (msb >> 8); best[5] = (byte) msb; best[6] = (byte) (lsb >> 8); best[7] = (byte) lsb;
            }
        }
        System.arraycopy(best, 0, out, o, 8);
    }
}
