package com.skullcane.hlslab;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Writes an H.264 + AAC mp4 without Android's MediaMuxer.
 *
 * Video samples arrive as Annex-B (start codes) access units, exactly as MediaExtractor gives them from a .ts file.
 * They are turned into length-prefixed NAL units (AUD / SPS / PPS are left out, the avcC header carries SPS / PPS).
 * Decode times and composition offsets are rebuilt from the presentation times, so B-frames come out right.
 * Plain Java, no Android classes, so it can be tested on a computer.
 */
public final class Mp4Writer {

    private static final int VT = 0;
    private static final int AT = 1;
    private static final int VIDEO_TS = 90000;
    private static final int MOVIE_TS = 1000;

    private static final class LongList {
        long[] a = new long[1024];
        int n = 0;
        void add(long v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }
    }

    private static final class IntList {
        int[] a = new int[1024];
        int n = 0;
        void add(int v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }
    }

    private static final class Track {
        final LongList ptsUs = new LongList();
        final IntList sizes = new IntList();
        final IntList syncs = new IntList();
        final LongList chunkOffsets = new LongList();
        final IntList chunkCounts = new IntList();
        int count = 0;
    }

    private final File outFile;
    private final BufferedOutputStream os;
    private long pos = 0;
    private final long mdatHeaderPos;
    private boolean closed = false;
    private int lastTrack = -1;

    private final Track video = new Track();
    private final Track audio = new Track();
    private int width, height;
    private List<byte[]> sps = new ArrayList<>();
    private List<byte[]> pps = new ArrayList<>();
    private boolean hasAudio = false;
    private int sampleRate, channels;
    private byte[] asc;

    private byte[] conv = new byte[1 << 20];

    public Mp4Writer(File out) throws IOException {
        outFile = out;
        os = new BufferedOutputStream(new FileOutputStream(out), 1 << 20);
        W f = new W();
        f.str("isom");
        f.u32(512);
        f.str("isom");
        f.str("iso2");
        f.str("avc1");
        f.str("mp41");
        byte[] ftyp = box("ftyp", f);
        put(ftyp, 0, ftyp.length);
        mdatHeaderPos = pos;
        W h = new W();
        h.u32(1);
        h.str("mdat");
        h.u64(0);
        byte[] hb = h.bytes();
        put(hb, 0, hb.length);
    }

    public void setVideo(int w, int h, List<byte[]> spsList, List<byte[]> ppsList) {
        width = w;
        height = h;
        sps = new ArrayList<>(spsList);
        pps = new ArrayList<>(ppsList);
    }

    public void setAudio(int rate, int ch, byte[] audioSpecificConfig) {
        hasAudio = true;
        sampleRate = rate;
        channels = ch;
        asc = audioSpecificConfig;
    }

    private void put(byte[] b, int off, int len) throws IOException {
        os.write(b, off, len);
        pos += len;
    }

    private void addSample(int t, Track tr, byte[] data, int off, int len, long ptsUs, boolean sync) throws IOException {
        if (lastTrack != t) {
            tr.chunkOffsets.add(pos);
            tr.chunkCounts.add(0);
            lastTrack = t;
        }
        tr.chunkCounts.a[tr.chunkCounts.n - 1]++;
        put(data, off, len);
        tr.sizes.add(len);
        tr.ptsUs.add(ptsUs);
        if (sync) tr.syncs.add(tr.count + 1);
        tr.count++;
    }

    public void addAudio(byte[] buf, int off, int len, long ptsUs) throws IOException {
        addSample(AT, audio, buf, off, len, ptsUs, false);
    }


    /**
     * Audio as MediaExtractor hands it over from a .ts file: several ADTS frames in one sample, each with a 7 or 9 byte
     * ADTS header. MP4 needs the raw AAC frames, one per sample, without those headers. Returns how many frames were
     * written (data that is not ADTS is written unchanged as one sample).
     */
    public int addAudioAdts(byte[] buf, int off, int len, long ptsUs, int rate) throws IOException {
        int p = off;
        int end = off + len;
        int k = 0;
        while (p + 7 <= end) {
            if ((buf[p] & 0xff) != 0xff || (buf[p + 1] & 0xf0) != 0xf0) break;
            int hdr = ((buf[p + 1] & 1) == 1) ? 7 : 9;
            int flen = ((buf[p + 3] & 3) << 11) | ((buf[p + 4] & 0xff) << 3) | ((buf[p + 5] & 0xff) >> 5);
            if (flen < hdr || p + flen > end) break;
            long t = ptsUs + Math.round(k * 1024.0 * 1_000_000.0 / rate);
            addSample(AT, audio, buf, p + hdr, flen - hdr, t, false);
            k++;
            p += flen;
        }
        if (k == 0) {
            addSample(AT, audio, buf, off, len, ptsUs, false);
            return 1;
        }
        return k;
    }

    /** One video access unit in Annex-B form. */
    public void addVideo(byte[] buf, int off, int len, long ptsUs, boolean extractorSync) throws IOException {
        int end = off + len;
        // find NAL starts
        int firstStart = findStart(buf, off, end);
        if (firstStart < 0) {
            // no start codes: assume it already is length-prefixed
            addSample(VT, video, buf, off, len, ptsUs, extractorSync);
            return;
        }
        if (conv.length < len + 4096) conv = new byte[len + 4096];
        int o = 0;
        boolean idr = false;
        int s = firstStart;
        while (s >= 0 && s < end) {
            int next = findStart(buf, s, end);
            int e = (next < 0) ? end : startCodeBegin(buf, next);
            while (e > s && buf[e - 1] == 0) e--;
            int size = e - s;
            if (size > 0) {
                int type = buf[s] & 0x1f;
                if (type == 5) idr = true;
                if (type != 9 && type != 7 && type != 8 && type != 12) {
                    if (o + size + 4 > conv.length) conv = Arrays.copyOf(conv, (o + size + 4) * 2);
                    conv[o++] = (byte) (size >>> 24);
                    conv[o++] = (byte) (size >>> 16);
                    conv[o++] = (byte) (size >>> 8);
                    conv[o++] = (byte) size;
                    System.arraycopy(buf, s, conv, o, size);
                    o += size;
                }
            }
            s = next;
        }
        if (o == 0) return; // nothing but headers
        addSample(VT, video, conv, 0, o, ptsUs, idr || extractorSync);
    }

    /** Index just after the next 00 00 01 at or after [from], or -1. */
    private static int findStart(byte[] b, int from, int end) {
        for (int i = from; i + 2 < end; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1) return i + 3;
        }
        return -1;
    }

    /** Where the start code that ends at [after] begins (3 or 4 bytes). */
    private static int startCodeBegin(byte[] b, int after) {
        int p = after - 3;
        return p;
    }

    // ------------------------------------------------------------------ finishing

    public void abort() {
        try {
            os.close();
        } catch (IOException ignored) {
        }
        outFile.delete();
    }

    public void finish() throws IOException {
        if (closed) return;
        closed = true;
        if (video.count == 0) {
            abort();
            throw new IOException("no video samples were written");
        }
        os.flush();
        os.close();
        long mdatEnd = pos;

        long base = Long.MAX_VALUE;
        for (int i = 0; i < video.ptsUs.n; i++) base = Math.min(base, video.ptsUs.a[i]);
        if (hasAudio && audio.count > 0) {
            for (int i = 0; i < audio.ptsUs.n; i++) base = Math.min(base, audio.ptsUs.a[i]);
        }

        boolean co64 = mdatEnd >= 0xFFFFFFFFL;
        W moov = new W();

        long[] vInfo = new long[3]; // media duration (ticks), lag (ticks), start offset (movie units)
        byte[] vtrak = videoTrak(base, co64, vInfo);
        long vMovieDur = vInfo[2] + vInfo[0] * MOVIE_TS / VIDEO_TS;
        long movieDur = vMovieDur;
        byte[] atrak = null;
        if (hasAudio && audio.count > 0) {
            long[] aInfo = new long[2]; // media duration (ticks), start offset (movie units)
            atrak = audioTrak(base, co64, aInfo);
            long aMovieDur = aInfo[1] + aInfo[0] * MOVIE_TS / sampleRate;
            movieDur = Math.max(movieDur, aMovieDur);
        }

        W mv = new W();
        mv.u32(0); // version + flags
        mv.u32(0);
        mv.u32(0);
        mv.u32(MOVIE_TS);
        mv.u32(movieDur);
        mv.u32(0x00010000);
        mv.u16(0x0100);
        mv.u16(0);
        mv.u32(0);
        mv.u32(0);
        mv.matrix();
        for (int i = 0; i < 6; i++) mv.u32(0);
        mv.u32(atrak != null ? 3 : 2);
        moov.raw(box("mvhd", mv));
        moov.raw(vtrak);
        if (atrak != null) moov.raw(atrak);
        byte[] moovBytes = box("moov", moov);

        try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw")) {
            raf.seek(mdatHeaderPos + 8);
            raf.writeLong(mdatEnd - mdatHeaderPos);
            raf.seek(mdatEnd);
            raf.write(moovBytes);
        }
    }

    private static long ticks(long us, long timescale) {
        return Math.round(us * (double) timescale / 1_000_000.0);
    }

    private byte[] videoTrak(long baseUs, boolean co64, long[] info) {
        int n = video.count;
        long[] pts = new long[n];
        for (int i = 0; i < n; i++) pts[i] = ticks(video.ptsUs.a[i] - baseUs, VIDEO_TS);
        long[] sorted = pts.clone();
        Arrays.sort(sorted);
        long lag = 0;
        for (int i = 0; i < n; i++) lag = Math.max(lag, sorted[i] - pts[i]);
        long s0 = sorted[0];
        long[] dts = new long[n];
        for (int i = 0; i < n; i++) dts[i] = sorted[i] - s0;

        // stts
        W stts = new W();
        stts.u32(0);
        List<long[]> runs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long d = (i + 1 < n) ? dts[i + 1] - dts[i] : (n > 1 ? dts[n - 1] - dts[n - 2] : 3000);
            if (d < 0) d = 0;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == d) runs.get(runs.size() - 1)[0]++;
            else runs.add(new long[]{1, d});
        }
        stts.u32(runs.size());
        for (long[] r : runs) {
            stts.u32(r[0]);
            stts.u32(r[1]);
        }
        long mediaDur = dts[n - 1] + (n > 1 ? dts[n - 1] - dts[n - 2] : 3000);

        // ctts
        W ctts = new W();
        ctts.u32(0);
        List<long[]> cr = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long c = pts[i] - sorted[i] + lag;
            if (!cr.isEmpty() && cr.get(cr.size() - 1)[1] == c) cr.get(cr.size() - 1)[0]++;
            else cr.add(new long[]{1, c});
        }
        ctts.u32(cr.size());
        for (long[] r : cr) {
            ctts.u32(r[0]);
            ctts.u32(r[1]);
        }

        // stss
        W stss = new W();
        stss.u32(0);
        stss.u32(video.syncs.n);
        for (int i = 0; i < video.syncs.n; i++) stss.u32(video.syncs.a[i]);

        byte[] entry = avc1Entry();
        long startOffsetMovie = Math.round(s0 * (double) MOVIE_TS / VIDEO_TS);
        long segMovie = Math.round(mediaDur * (double) MOVIE_TS / VIDEO_TS);
        info[0] = mediaDur;
        info[1] = lag;
        info[2] = startOffsetMovie;

        W elst = new W();
        elst.u32(0);
        boolean empty = startOffsetMovie > 0;
        elst.u32(empty ? 2 : 1);
        if (empty) {
            elst.u32(startOffsetMovie);
            elst.u32(0xFFFFFFFFL);
            elst.u32(0x00010000);
        }
        elst.u32(segMovie);
        elst.u32(lag);
        elst.u32(0x00010000);

        return trak(1, true, width, height, startOffsetMovie + segMovie, byteElst(elst), VIDEO_TS, mediaDur, "vide", "VideoHandler",
                vmhd(), entry, stts, ctts, stss, video, co64);
    }

    private byte[] audioTrak(long baseUs, boolean co64, long[] info) {
        int n = audio.count;
        long[] a = new long[n];
        for (int i = 0; i < n; i++) a[i] = ticks(audio.ptsUs.a[i] - baseUs, sampleRate);
        long a0 = a[0];
        long[] dts = new long[n];
        for (int i = 0; i < n; i++) dts[i] = Math.max(0, a[i] - a0);
        for (int i = 1; i < n; i++) if (dts[i] < dts[i - 1]) dts[i] = dts[i - 1];

        W stts = new W();
        stts.u32(0);
        List<long[]> runs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long d = (i + 1 < n) ? dts[i + 1] - dts[i] : (n > 1 ? dts[n - 1] - dts[n - 2] : 1024);
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == d) runs.get(runs.size() - 1)[0]++;
            else runs.add(new long[]{1, d});
        }
        stts.u32(runs.size());
        for (long[] r : runs) {
            stts.u32(r[0]);
            stts.u32(r[1]);
        }
        long mediaDur = dts[n - 1] + (n > 1 ? dts[n - 1] - dts[n - 2] : 1024);
        long startOffsetMovie = Math.round(a0 * (double) MOVIE_TS / sampleRate);
        long segMovie = Math.round(mediaDur * (double) MOVIE_TS / sampleRate);
        info[0] = mediaDur;
        info[1] = startOffsetMovie;

        W elst = new W();
        elst.u32(0);
        boolean empty = startOffsetMovie > 0;
        elst.u32(empty ? 2 : 1);
        if (empty) {
            elst.u32(startOffsetMovie);
            elst.u32(0xFFFFFFFFL);
            elst.u32(0x00010000);
        }
        elst.u32(segMovie);
        elst.u32(0);
        elst.u32(0x00010000);

        return trak(2, false, 0, 0, startOffsetMovie + segMovie, byteElst(elst), sampleRate, mediaDur, "soun", "SoundHandler",
                smhd(), mp4aEntry(), stts, null, null, audio, co64);
    }

    private static byte[] byteElst(W elst) {
        return boxRaw("edts", boxW("elst", elst));
    }

    private static byte[] vmhd() {
        W w = new W();
        w.u32(1);
        w.u16(0);
        w.u16(0);
        w.u16(0);
        w.u16(0);
        return box("vmhd", w);
    }

    private static byte[] smhd() {
        W w = new W();
        w.u32(0);
        w.u16(0);
        w.u16(0);
        return box("smhd", w);
    }

    private byte[] trak(int id, boolean isVideo, int w, int h, long trackDurMovie, byte[] edts, long timescale, long mediaDur,
                        String handler, String hname, byte[] mediaHeader, byte[] sampleEntry, W stts, W ctts, W stss,
                        Track tr, boolean co64) {
        W tk = new W();
        tk.u32(0x00000003);
        tk.u32(0);
        tk.u32(0);
        tk.u32(id);
        tk.u32(0);
        tk.u32(trackDurMovie);
        tk.u32(0);
        tk.u32(0);
        tk.u16(0);
        tk.u16(0);
        tk.u16(isVideo ? 0 : 0x0100);
        tk.u16(0);
        tk.matrix();
        tk.u32((long) w << 16);
        tk.u32((long) h << 16);

        W md = new W();
        md.u32(0);
        md.u32(0);
        md.u32(0);
        md.u32(timescale);
        md.u32(mediaDur);
        md.u16(0x55c4);
        md.u16(0);

        W hd = new W();
        hd.u32(0);
        hd.u32(0);
        hd.str(handler);
        hd.u32(0);
        hd.u32(0);
        hd.u32(0);
        hd.str(hname);
        hd.u8(0);

        W url = new W();
        url.u32(1);
        W dref = new W();
        dref.u32(0);
        dref.u32(1);
        dref.raw(box("url ", url));
        byte[] dinf = boxRaw("dinf", boxW("dref", dref));

        W stsd = new W();
        stsd.u32(0);
        stsd.u32(1);
        stsd.raw(sampleEntry);

        // stsc
        W stsc = new W();
        stsc.u32(0);
        List<long[]> sc = new ArrayList<>();
        for (int i = 0; i < tr.chunkCounts.n; i++) {
            int c = tr.chunkCounts.a[i];
            if (sc.isEmpty() || sc.get(sc.size() - 1)[1] != c) sc.add(new long[]{i + 1, c});
        }
        stsc.u32(sc.size());
        for (long[] r : sc) {
            stsc.u32(r[0]);
            stsc.u32(r[1]);
            stsc.u32(1);
        }

        W stsz = new W();
        stsz.u32(0);
        stsz.u32(0);
        stsz.u32(tr.sizes.n);
        for (int i = 0; i < tr.sizes.n; i++) stsz.u32(tr.sizes.a[i]);

        W co = new W();
        co.u32(0);
        co.u32(tr.chunkOffsets.n);
        for (int i = 0; i < tr.chunkOffsets.n; i++) {
            if (co64) co.u64(tr.chunkOffsets.a[i]);
            else co.u32(tr.chunkOffsets.a[i]);
        }

        W stbl = new W();
        stbl.raw(boxW("stsd", stsd));
        stbl.raw(boxW("stts", stts));
        if (ctts != null) stbl.raw(boxW("ctts", ctts));
        if (stss != null) stbl.raw(boxW("stss", stss));
        stbl.raw(boxW("stsc", stsc));
        stbl.raw(boxW("stsz", stsz));
        stbl.raw(boxW(co64 ? "co64" : "stco", co));

        W minf = new W();
        minf.raw(mediaHeader);
        minf.raw(dinf);
        minf.raw(boxW("stbl", stbl));

        W mdia = new W();
        mdia.raw(boxW("mdhd", md));
        mdia.raw(boxW("hdlr", hd));
        mdia.raw(boxW("minf", minf));

        W trak = new W();
        trak.raw(boxW("tkhd", tk));
        trak.raw(edts);
        trak.raw(boxW("mdia", mdia));
        return box("trak", trak);
    }

    private byte[] avc1Entry() {
        W e = new W();
        for (int i = 0; i < 6; i++) e.u8(0);
        e.u16(1);
        e.u16(0);
        e.u16(0);
        e.u32(0);
        e.u32(0);
        e.u32(0);
        e.u16(width);
        e.u16(height);
        e.u32(0x00480000);
        e.u32(0x00480000);
        e.u32(0);
        e.u16(1);
        for (int i = 0; i < 32; i++) e.u8(0);
        e.u16(0x0018);
        e.u16(0xFFFF);

        byte[] s0 = sps.get(0);
        W c = new W();
        c.u8(1);
        c.u8(s0[1] & 0xff);
        c.u8(s0[2] & 0xff);
        c.u8(s0[3] & 0xff);
        c.u8(0xFF);
        c.u8(0xE0 | sps.size());
        for (byte[] s : sps) {
            c.u16(s.length);
            c.bytes(s);
        }
        c.u8(pps.size());
        for (byte[] p : pps) {
            c.u16(p.length);
            c.bytes(p);
        }
        int profile = s0[1] & 0xff;
        if (profile == 100 || profile == 110 || profile == 122 || profile == 144) {
            int[] f = spsFormat(s0);
            c.u8(0xFC | f[0]);
            c.u8(0xF8 | f[1]);
            c.u8(0xF8 | f[2]);
            c.u8(0);
        }
        e.raw(box("avcC", c));
        return box("avc1", e);
    }

    /** chroma_format_idc, bit depth luma - 8, bit depth chroma - 8 (defaults 1, 0, 0 if unreadable). */
    private static int[] spsFormat(byte[] sps) {
        try {
            ByteArrayOutputStream u = new ByteArrayOutputStream();
            int zeros = 0;
            for (int i = 4; i < sps.length; i++) {
                int b = sps[i] & 0xff;
                if (zeros >= 2 && b == 3) {
                    zeros = 0;
                    continue;
                }
                zeros = (b == 0) ? zeros + 1 : 0;
                u.write(b);
            }
            byte[] d = u.toByteArray();
            int[] bit = {0};
            ue(d, bit); // seq_parameter_set_id
            int chroma = ue(d, bit);
            if (chroma == 3) bit[0]++;
            int luma = ue(d, bit);
            int chromaDepth = ue(d, bit);
            if (chroma < 0 || chroma > 3 || luma < 0 || luma > 6 || chromaDepth < 0 || chromaDepth > 6) return new int[]{1, 0, 0};
            return new int[]{chroma, luma, chromaDepth};
        } catch (RuntimeException e) {
            return new int[]{1, 0, 0};
        }
    }

    private static int ue(byte[] d, int[] bit) {
        int zeros = 0;
        while (bitAt(d, bit[0]++) == 0) {
            zeros++;
            if (zeros > 31) throw new RuntimeException("bad exp-golomb");
        }
        int v = 0;
        for (int i = 0; i < zeros; i++) v = (v << 1) | bitAt(d, bit[0]++);
        return (1 << zeros) - 1 + v;
    }

    private static int bitAt(byte[] d, int p) {
        int i = p >> 3;
        if (i >= d.length) throw new RuntimeException("out of data");
        return (d[i] >> (7 - (p & 7))) & 1;
    }

    private byte[] mp4aEntry() {
        W e = new W();
        for (int i = 0; i < 6; i++) e.u8(0);
        e.u16(1);
        e.u32(0);
        e.u32(0);
        e.u16(channels);
        e.u16(16);
        e.u16(0);
        e.u16(0);
        e.u32((long) sampleRate << 16);

        byte[] cfg = asc;
        W dec = new W();
        dec.u8(0x40);
        dec.u8(0x15);
        dec.u8(0);
        dec.u8(0);
        dec.u8(0);
        dec.u32(0);
        dec.u32(0);
        dec.u8(0x05);
        dec.len(cfg.length);
        dec.bytes(cfg);

        W es = new W();
        es.u16(0);
        es.u8(0);
        es.u8(0x04);
        es.len(dec.size());
        es.raw(dec.bytes());
        es.u8(0x06);
        es.len(1);
        es.u8(0x02);

        W esds = new W();
        esds.u32(0);
        esds.u8(0x03);
        esds.len(es.size());
        esds.raw(es.bytes());
        e.raw(box("esds", esds));
        return box("mp4a", e);
    }

    // ------------------------------------------------------------------ byte helpers

    private static byte[] box(String type, W payload) {
        return boxW(type, payload);
    }

    private static byte[] boxRaw(String type, byte[] p) {
        W w = new W();
        w.u32(8 + p.length);
        w.str(type);
        w.raw(p);
        return w.bytes();
    }

    private static byte[] boxW(String type, W payload) {
        byte[] p = payload.bytes();
        W w = new W();
        w.u32(8 + p.length);
        w.str(type);
        w.raw(p);
        return w.bytes();
    }

    private static final class W {
        private final ByteArrayOutputStream o = new ByteArrayOutputStream();

        void u8(int v) {
            o.write(v & 0xff);
        }

        void u16(long v) {
            o.write((int) (v >> 8) & 0xff);
            o.write((int) v & 0xff);
        }

        void u32(long v) {
            o.write((int) (v >> 24) & 0xff);
            o.write((int) (v >> 16) & 0xff);
            o.write((int) (v >> 8) & 0xff);
            o.write((int) v & 0xff);
        }

        void u64(long v) {
            u32(v >>> 32);
            u32(v & 0xFFFFFFFFL);
        }

        void str(String s) {
            for (int i = 0; i < s.length(); i++) o.write(s.charAt(i));
        }

        void bytes(byte[] b) {
            o.write(b, 0, b.length);
        }

        void raw(byte[] b) {
            bytes(b);
        }

        void raw(W other) {
            bytes(other.bytes());
        }

        /** MPEG-4 descriptor length, always in the 4-byte form. */
        void len(int n) {
            o.write(0x80 | ((n >> 21) & 0x7f));
            o.write(0x80 | ((n >> 14) & 0x7f));
            o.write(0x80 | ((n >> 7) & 0x7f));
            o.write(n & 0x7f);
        }

        void matrix() {
            u32(0x00010000);
            u32(0);
            u32(0);
            u32(0);
            u32(0x00010000);
            u32(0);
            u32(0);
            u32(0);
            u32(0x40000000);
        }

        int size() {
            return o.size();
        }

        byte[] bytes() {
            return o.toByteArray();
        }
    }
}
