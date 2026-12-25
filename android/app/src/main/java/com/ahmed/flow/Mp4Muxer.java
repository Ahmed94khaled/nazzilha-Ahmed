package com.ahmed.flow;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java MP4 muxer for YouTube HLS downloads: the HLS variants are
 * video-only (H.264 in MPEG-TS segments) and the audio is a separate
 * AAC rendition (ID3 + ADTS segments), so downloading a variant alone
 * produced a silent file (Ahmed, v1.11). This muxes the two downloaded
 * streams into one MP4 (H.264 + AAC, stream copy, no re-encode).
 * No Android APIs: unit-testable on a desktop JVM against real segments.
 */
public final class Mp4Muxer {
    private Mp4Muxer() {}

    static final class Sample {
        long off; int size; long dts; long pts; boolean key;
    }

    /** Mux H.264 TS video + AAC ADTS audio into an MP4 file. */
    public static void mux(File videoTs, File audioRaw, File out, int width, int height) throws Exception {
        File esTmp = new File(out.getParentFile(), out.getName() + ".es.tmp");
        try {
            VideoTrack vt = parseTsVideo(videoTs, esTmp);
            AudioTrack at = parseAdts(audioRaw);
            if (vt.samples.isEmpty()) throw new IOException("no video samples");
            if (at.samples.isEmpty()) throw new IOException("no audio samples");
            if (vt.sps == null || vt.pps == null) throw new IOException("missing SPS/PPS");
            writeMp4(vt, at, esTmp, audioRaw, out, width > 0 ? width : 1280, height > 0 ? height : 720);
        } finally {
            esTmp.delete();
        }
    }

    // ---------- MPEG-TS H.264 extraction ----------
    static final class VideoTrack {
        final List<Sample> samples = new ArrayList<>();
        byte[] sps, pps;
        long duration; // 90kHz units
    }

    private static VideoTrack parseTsVideo(File ts, File esTmp) throws Exception {
        VideoTrack vt = new VideoTrack();
        int pmtPid = -1, videoPid = -1;
        ByteArrayOutputStream pes = null;
        long pesPts = 0, pesDts = 0;
        byte[] pkt = new byte[188];
        try (java.io.PushbackInputStream in = new java.io.PushbackInputStream(
                 new BufferedInputStream(new FileInputStream(ts), 1 << 16), 188 * 4);
             OutputStream es = new BufferedOutputStream(new FileOutputStream(esTmp), 1 << 16)) {
            long esOff = 0;
            while (readPacket(in, pkt)) {
                int pid = ((pkt[1] & 0x1f) << 8) | (pkt[2] & 0xff);
                boolean pusi = (pkt[1] & 0x40) != 0;
                int afc = (pkt[3] >> 4) & 3;
                if (afc == 0 || afc == 2) continue;
                int off = 4;
                if (afc == 3) off += 1 + (pkt[off] & 0xff);
                if (off >= 188) continue;
                if (pid == 0 && pusi) {
                    int q = off + 1 + (pkt[off] & 0xff) + 8;
                    while (q + 4 <= 188) {
                        int prog = ((pkt[q] & 0xff) << 8) | (pkt[q + 1] & 0xff);
                        if (prog != 0) { pmtPid = ((pkt[q + 2] & 0x1f) << 8) | (pkt[q + 3] & 0xff); break; }
                        q += 4;
                    }
                } else if (pid == pmtPid && pusi && videoPid < 0) {
                    int q = off + 1 + (pkt[off] & 0xff);
                    int secLen = ((pkt[q + 1] & 0x0f) << 8) | (pkt[q + 2] & 0xff);
                    int end = Math.min(188, q + 3 + secLen - 4);
                    q += 12;
                    q += ((pkt[q - 2] & 0x0f) << 8) | (pkt[q - 1] & 0xff);
                    while (q + 5 <= end) {
                        int type = pkt[q] & 0xff;
                        int epid = ((pkt[q + 1] & 0x1f) << 8) | (pkt[q + 2] & 0xff);
                        int esInfo = ((pkt[q + 3] & 0x0f) << 8) | (pkt[q + 4] & 0xff);
                        if (type == 0x1b) videoPid = epid; // H.264
                        q += 5 + esInfo;
                    }
                } else if (pid == videoPid) {
                    if (pusi) {
                        if (pes != null) esOff = finishPes(vt, pes.toByteArray(), pesPts, pesDts, es, esOff);
                        pes = new ByteArrayOutputStream();
                        pesPts = pesDts = 0;
                        if (off + 9 <= 188 && pkt[off] == 0 && pkt[off + 1] == 0 && pkt[off + 2] == 1) {
                            int flags = pkt[off + 7] & 0xff;
                            int hdrLen = pkt[off + 8] & 0xff;
                            if ((flags & 0x80) != 0 && off + 14 <= 188) pesPts = readTs(pkt, off + 9);
                            pesDts = pesPts;
                            if ((flags & 0x40) != 0 && off + 19 <= 188) pesDts = readTs(pkt, off + 14);
                            int start = off + 9 + hdrLen;
                            if (start < 188) pes.write(pkt, start, 188 - start);
                        }
                    } else if (pes != null) {
                        pes.write(pkt, off, 188 - off);
                    }
                }
            }
            if (pes != null) finishPes(vt, pes.toByteArray(), pesPts, pesDts, es, esOff);
        }
        if (!vt.samples.isEmpty()) {
            long dts0 = vt.samples.get(0).dts;
            long lastDelta = 3600;
            for (int i = 0; i < vt.samples.size(); i++) {
                Sample s = vt.samples.get(i);
                s.dts -= dts0; s.pts -= dts0;
                if (i > 0) {
                    long d = s.dts - vt.samples.get(i - 1).dts;
                    if (d > 0) lastDelta = d;
                }
            }
            vt.duration = vt.samples.get(vt.samples.size() - 1).dts + lastDelta;
        }
        return vt;
    }

    private static long readTs(byte[] b, int o) {
        return (((long) ((b[o] >> 1) & 7)) << 30) | ((long) (b[o + 1] & 0xff) << 22)
            | ((long) ((b[o + 2] >> 1) & 0x7f) << 15) | ((long) (b[o + 3] & 0xff) << 7)
            | ((b[o + 4] >> 1) & 0x7f);
    }

    private static boolean readPacket(java.io.PushbackInputStream in, byte[] pkt) throws IOException {
        int n = 0;
        while (n < 188) {
            int r = in.read(pkt, n, 188 - n);
            if (r < 0) return false;
            n += r;
        }
        if (pkt[0] != 0x47) {
            // Resync (e.g. a non-TS prefix was prepended): scan forward for
            // a sync byte repeating every 188 bytes, push back the rest.
            byte[] buf = new byte[188 * 3];
            System.arraycopy(pkt, 0, buf, 0, 188);
            int have = 188;
            while (have < buf.length) {
                int r = in.read(buf, have, buf.length - have);
                if (r < 0) break;
                have += r;
            }
            for (int i = 1; i + 376 < have; i++) {
                if (buf[i] == 0x47 && buf[i + 188] == 0x47 && buf[i + 376] == 0x47) {
                    System.arraycopy(buf, i, pkt, 0, 188);
                    if (have > i + 188) in.unread(buf, i + 188, have - i - 188);
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    /** Convert one PES payload (Annex B) to an AVCC sample in the ES file. */
    private static long finishPes(VideoTrack vt, byte[] d, long pts, long dts,
                                  OutputStream es, long esOff) throws IOException {
        List<int[]> nals = new ArrayList<>(); // [start, len, type]
        int i = 0;
        while (i + 3 < d.length) {
            int sc = -1, scLen = 0;
            for (int j = i; j + 3 <= d.length; j++) {
                if (d[j] == 0 && d[j + 1] == 0 && d[j + 2] == 1) { sc = j; scLen = 3; break; }
                if (j + 4 <= d.length && d[j] == 0 && d[j + 1] == 0 && d[j + 2] == 0 && d[j + 3] == 1) {
                    sc = j; scLen = 4; break;
                }
            }
            if (sc < 0) break;
            int start = sc + scLen;
            int end = d.length;
            for (int j = start; j + 3 <= d.length; j++) {
                if (d[j] == 0 && d[j + 1] == 0 && (d[j + 2] == 1
                        || (j + 4 <= d.length && d[j + 2] == 0 && d[j + 3] == 1))) { end = j; break; }
            }
            // trim trailing zero bytes of emulation-prevention padding
            int e = end;
            while (e > start && d[e - 1] == 0) e--;
            if (e > start) nals.add(new int[]{start, e - start, d[start] & 0x1f});
            i = end;
        }
        Sample s = new Sample();
        s.off = esOff; s.dts = dts; s.pts = pts;
        int size = 0;
        for (int[] nal : nals) {
            int type = nal[2];
            if (type == 7 && vt.sps == null) {
                vt.sps = new byte[nal[1]]; System.arraycopy(d, nal[0], vt.sps, 0, nal[1]);
            } else if (type == 8 && vt.pps == null) {
                vt.pps = new byte[nal[1]]; System.arraycopy(d, nal[0], vt.pps, 0, nal[1]);
            }
            if (type == 9 || type == 6 || type == 7 || type == 8) continue; // AUD/SEI/SPS/PPS
            if (type == 5) s.key = true;
            es.write((nal[1] >>> 24) & 0xff); es.write((nal[1] >>> 16) & 0xff);
            es.write((nal[1] >>> 8) & 0xff); es.write(nal[1] & 0xff);
            es.write(d, nal[0], nal[1]);
            size += 4 + nal[1];
        }
        if (size == 0) return esOff;
        s.size = size;
        vt.samples.add(s);
        return esOff + size;
    }

    // ---------- AAC ADTS parsing ----------
    static final class AudioTrack {
        final List<Sample> samples = new ArrayList<>();
        int sampleRate, channels, profile, samplingIndex;
        long duration; // in sample-rate units
    }

    private static final int[] SR_TABLE = {96000, 88200, 64000, 48000, 44100, 32000,
        24000, 22050, 16000, 12000, 11025, 8000, 7350};

    private static AudioTrack parseAdts(File f) throws Exception {
        AudioTrack at = new AudioTrack();
        byte[] buf = readAll(f);
        int i = 0;
        while (i + 7 <= buf.length) {
            if (buf[i] == 'I' && buf[i + 1] == 'D' && buf[i + 2] == '3' && i + 10 <= buf.length) {
                int sz = ((buf[i + 6] & 0x7f) << 21) | ((buf[i + 7] & 0x7f) << 14)
                    | ((buf[i + 8] & 0x7f) << 7) | (buf[i + 9] & 0x7f);
                i += 10 + sz + ((buf[i + 5] & 0x10) != 0 ? 10 : 0);
                continue;
            }
            if ((buf[i] & 0xff) == 0xff && (buf[i + 1] & 0xf6) == 0xf0) {
                int profile = ((buf[i + 2] >> 6) & 3) + 1;
                int srIdx = (buf[i + 2] >> 2) & 0x0f;
                int chan = ((buf[i + 2] & 1) << 2) | ((buf[i + 3] >> 6) & 3);
                int frameLen = ((buf[i + 3] & 3) << 11) | ((buf[i + 4] & 0xff) << 3)
                    | ((buf[i + 5] >> 5) & 7);
                boolean crc = (buf[i + 1] & 1) == 0;
                int hdr = crc ? 9 : 7;
                if (srIdx < SR_TABLE.length && frameLen >= hdr && i + frameLen <= buf.length
                        && chan > 0 && chan <= 7) {
                    if (at.samples.isEmpty()) {
                        at.profile = profile; at.samplingIndex = srIdx;
                        at.sampleRate = SR_TABLE[srIdx]; at.channels = chan;
                    }
                    Sample s = new Sample();
                    s.off = i + hdr; s.size = frameLen - hdr;
                    s.dts = s.pts = (long) at.samples.size() * 1024;
                    s.key = true;
                    at.samples.add(s);
                    i += frameLen;
                    continue;
                }
            }
            i++;
        }
        at.duration = (long) at.samples.size() * 1024;
        return at;
    }

    /** Extract clean ADTS frames (skip ID3 tags) — for audio-only saves. */
    public static byte[] extractAdts(File f) throws Exception {
        AudioTrack at = parseAdts(f);
        if (at.samples.isEmpty()) return null;
        byte[] buf = readAll(f);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Re-emit with original headers: sample.off points past the header,
        // header is 7 bytes before it (9 with CRC — detect sync position).
        for (Sample s : at.samples) {
            int hdrStart = (int) s.off - 7;
            if (hdrStart < 0 || (buf[hdrStart] & 0xff) != 0xff) hdrStart = (int) s.off - 9;
            if (hdrStart < 0) continue;
            int frameLen = ((buf[hdrStart + 3] & 3) << 11) | ((buf[hdrStart + 4] & 0xff) << 3)
                | ((buf[hdrStart + 5] >> 5) & 7);
            out.write(buf, hdrStart, frameLen);
        }
        return out.size() > 0 ? out.toByteArray() : null;
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] buf = new byte[(int) Math.min(f.length(), 512L * 1024 * 1024)];
        try (InputStream in = new FileInputStream(f)) {
            int n = 0, r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
        }
        return buf;
    }

    // ---------- MP4 writing ----------
    private static void writeMp4(VideoTrack vt, AudioTrack at, File esTmp, File audioRaw,
                                 File out, int width, int height) throws Exception {
        // Chunking: ~1 second per chunk, interleaved by time.
        List<int[]> vChunks = chunkRanges(vt.samples, 90000);
        List<int[]> aChunks = chunkRanges(at.samples, at.sampleRate);
        // mdat layout order: merge chunks by start time (seconds).
        List<Object[]> order = new ArrayList<>(); // [isVideo, chunkIndex, startSec]
        for (int i = 0; i < vChunks.size(); i++)
            order.add(new Object[]{true, i, vt.samples.get(vChunks.get(i)[0]).dts / 90000.0});
        for (int i = 0; i < aChunks.size(); i++)
            order.add(new Object[]{false, i, at.samples.get(aChunks.get(i)[0]).dts / (double) at.sampleRate});
        order.sort((a, b) -> Double.compare((Double) a[2], (Double) b[2]));

        byte[] ftyp = ftyp();
        // moov size depends on chunk offsets digit width only via stco/co64
        // choice; build once with placeholder offsets to measure, then rebuild.
        long[] vOff = new long[vChunks.size()], aOff = new long[aChunks.size()];
        byte[] moov = moov(vt, at, width, height, vChunks, aChunks, vOff, aOff);
        long mdatStart = ftyp.length + moov.length + 8L;
        long pos = mdatStart;
        for (Object[] o : order) {
            boolean isV = (Boolean) o[0]; int ci = (Integer) o[1];
            List<Sample> samples = isV ? vt.samples : at.samples;
            int[] range = isV ? vChunks.get(ci) : aChunks.get(ci);
            if (isV) vOff[ci] = pos; else aOff[ci] = pos;
            for (int s = range[0]; s < range[1]; s++) pos += samples.get(s).size;
        }
        long mdatSize = pos - mdatStart + 8;
        moov = moov(vt, at, width, height, vChunks, aChunks, vOff, aOff);

        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 1 << 16);
             RandomAccessFile es = new RandomAccessFile(esTmp, "r");
             RandomAccessFile au = new RandomAccessFile(audioRaw, "r")) {
            os.write(ftyp);
            os.write(moov);
            DataOutputStream d = new DataOutputStream(os);
            if (mdatSize > 0xffffffffL) {
                d.writeInt(1); d.writeBytes("mdat"); d.writeLong(mdatSize + 8);
            } else {
                d.writeInt((int) mdatSize); d.writeBytes("mdat");
            }
            byte[] buf = new byte[1 << 16];
            for (Object[] o : order) {
                boolean isV = (Boolean) o[0]; int ci = (Integer) o[1];
                List<Sample> samples = isV ? vt.samples : at.samples;
                int[] range = isV ? vChunks.get(ci) : aChunks.get(ci);
                RandomAccessFile src = isV ? es : au;
                for (int s = range[0]; s < range[1]; s++) {
                    Sample sm = samples.get(s);
                    src.seek(sm.off);
                    int left = sm.size;
                    while (left > 0) {
                        int n = src.read(buf, 0, Math.min(buf.length, left));
                        if (n < 0) throw new IOException("short sample data");
                        os.write(buf, 0, n); left -= n;
                    }
                }
            }
            d.flush();
        }
    }

    private static List<int[]> chunkRanges(List<Sample> samples, long timescale) {
        List<int[]> chunks = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= samples.size(); i++) {
            if (i == samples.size()
                    || samples.get(i).dts - samples.get(start).dts >= timescale) {
                chunks.add(new int[]{start, i});
                start = i;
            }
        }
        return chunks;
    }

    private static byte[] ftyp() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.writeInt(32); d.writeBytes("ftyp");
        d.writeBytes("isom"); d.writeInt(0x200);
        d.writeBytes("isom"); d.writeBytes("iso2"); d.writeBytes("avc1"); d.writeBytes("mp41");
        d.flush();
        return b.toByteArray();
    }

    private static byte[] box(String type, byte[]... parts) throws IOException {
        int size = 8;
        for (byte[] p : parts) size += p.length;
        ByteArrayOutputStream b = new ByteArrayOutputStream(size);
        DataOutputStream d = new DataOutputStream(b);
        d.writeInt(size); d.writeBytes(type);
        for (byte[] p : parts) d.write(p);
        d.flush();
        return b.toByteArray();
    }

    private static byte[] fullBox(String type, int version, int flags, byte[]... parts) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.write(version);
        head.write((flags >> 16) & 0xff); head.write((flags >> 8) & 0xff); head.write(flags & 0xff);
        byte[][] all = new byte[parts.length + 1][];
        all[0] = head.toByteArray();
        System.arraycopy(parts, 0, all, 1, parts.length);
        return box(type, all);
    }

    private static byte[] ints(int... vals) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        for (int v : vals) d.writeInt(v);
        d.flush();
        return b.toByteArray();
    }

    private static long now1904() {
        return System.currentTimeMillis() / 1000 + 2082844800L;
    }

    private static byte[] moov(VideoTrack vt, AudioTrack at, int width, int height,
                               List<int[]> vChunks, List<int[]> aChunks,
                               long[] vOff, long[] aOff) throws IOException {
        long durMs = Math.max(vt.duration * 1000 / 90000,
            at.sampleRate > 0 ? at.duration * 1000 / at.sampleRate : 0);
        byte[] mvhd = fullBox("mvhd", 0, 0,
            ints((int) now1904(), (int) now1904(), 1000, (int) durMs),
            ints(0x00010000, 0x01000000, 0, 0, 0),
            ints(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000),
            ints(0, 0, 0, 0, 0, 0, 3));
        byte[] vTrak = trak(1, true, vt.samples, 90000, vt.duration, width, height,
            vChunks, vOff, vt, null);
        byte[] aTrak = trak(2, false, at.samples, at.sampleRate, at.duration, 0, 0,
            aChunks, aOff, null, at);
        return box("moov", mvhd, vTrak, aTrak);
    }

    private static byte[] trak(int id, boolean video, List<Sample> samples, long timescale,
                               long duration, int width, int height,
                               List<int[]> chunks, long[] chunkOff,
                               VideoTrack vt, AudioTrack at) throws IOException {
        long durMs = timescale > 0 ? duration * 1000 / timescale : 0;
        ByteArrayOutputStream tk = new ByteArrayOutputStream();
        DataOutputStream td = new DataOutputStream(tk);
        td.writeInt((int) now1904()); td.writeInt((int) now1904());
        td.writeInt(id); td.writeInt(0); td.writeInt((int) durMs);
        td.writeLong(0); td.writeShort(0); td.writeShort(video ? 0 : 0x0100);
        td.writeShort(video ? 0 : 0); td.writeShort(0);
        int[] matrix = {0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000};
        for (int m : matrix) td.writeInt(m);
        td.writeInt(width << 16); td.writeInt(height << 16);
        td.flush();
        byte[] tkhd = fullBox("tkhd", 0, 3, tk.toByteArray());

        byte[] mdhd = fullBox("mdhd", 0, 0,
            ints((int) now1904(), (int) now1904(), (int) timescale, (int) duration),
            new byte[]{0x55, (byte) 0xc4, 0, 0}); // language 'und'
        ByteArrayOutputStream hd = new ByteArrayOutputStream();
        DataOutputStream hdD = new DataOutputStream(hd);
        hdD.writeInt(0); hdD.writeBytes(video ? "vide" : "soun");
        hdD.writeInt(0); hdD.writeInt(0); hdD.writeInt(0);
        hdD.writeBytes(video ? "VideoHandler\0" : "SoundHandler\0");
        hdD.flush();
        byte[] hdlr = fullBox("hdlr", 0, 0, hd.toByteArray());

        byte[] mediaHeader = video
            ? fullBox("vmhd", 0, 1, new byte[]{0, 0, 0, 0, 0, 0, 0, 0})
            : fullBox("smhd", 0, 0, new byte[]{0, 0, 0, 0});
        byte[] dinf = box("dinf", fullBox("dref", 0, 0,
            ints(1), fullBox("url ", 0, 1)));
        byte[] stbl = stbl(video, samples, chunks, chunkOff, width, height, vt, at);
        byte[] minf = box("minf", mediaHeader, dinf, stbl);
        byte[] mdia = box("mdia", mdhd, hdlr, minf);
        return box("trak", tkhd, mdia);
    }

    private static byte[] stbl(boolean video, List<Sample> samples, List<int[]> chunks,
                               long[] chunkOff, int width, int height,
                               VideoTrack vt, AudioTrack at) throws IOException {
        // stsd
        byte[] entry;
        if (video) {
            ByteArrayOutputStream e = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(e);
            d.write(new byte[6]); d.writeShort(1);       // reserved + data ref
            d.writeShort(0); d.writeShort(0); d.writeInt(0); d.writeInt(0); d.writeInt(0);
            d.writeShort(width); d.writeShort(height);
            d.writeInt(0x00480000); d.writeInt(0x00480000); // 72 dpi
            d.writeInt(0); d.writeShort(1);
            d.write(new byte[32]);                        // compressor name
            d.writeShort(0x18); d.writeShort(-1);
            // avcC
            ByteArrayOutputStream c = new ByteArrayOutputStream();
            c.write(1);
            c.write(vt.sps.length > 1 ? vt.sps[1] : 0x64);
            c.write(vt.sps.length > 2 ? vt.sps[2] : 0);
            c.write(vt.sps.length > 3 ? vt.sps[3] : 0x28);
            c.write(0xff); // 4-byte lengths
            c.write(0xe1);
            c.write((vt.sps.length >> 8) & 0xff); c.write(vt.sps.length & 0xff);
            c.write(vt.sps);
            c.write(1);
            c.write((vt.pps.length >> 8) & 0xff); c.write(vt.pps.length & 0xff);
            c.write(vt.pps);
            d.write(box("avcC", c.toByteArray()));
            d.flush();
            entry = box("avc1", e.toByteArray());
        } else {
            ByteArrayOutputStream e = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(e);
            d.write(new byte[6]); d.writeShort(1);
            d.writeLong(0); d.writeShort(at.channels); d.writeShort(16);
            d.writeShort(0); d.writeShort(0);
            d.writeInt(at.sampleRate << 16);
            // esds with AudioSpecificConfig
            int asc = (at.profile << 11) | (at.samplingIndex << 7) | (at.channels << 3);
            ByteArrayOutputStream es = new ByteArrayOutputStream();
            es.write(0x03); es.write(0x19); es.write(0); es.write(2); es.write(0); // ES_Descriptor
            es.write(0x04); es.write(0x11); es.write(0x40); es.write(0x15);         // DecoderConfig
            es.write(new byte[3]);                                                  // bufferSizeDB
            es.write(new byte[8]);                                                  // max/avg bitrate
            es.write(0x05); es.write(2);                                            // DecSpecificInfo
            es.write((asc >> 8) & 0xff); es.write(asc & 0xff);
            es.write(0x06); es.write(1); es.write(2);                               // SLConfig
            d.write(fullBox("esds", 0, 0, es.toByteArray()));
            d.flush();
            entry = box("mp4a", e.toByteArray());
        }
        byte[] stsd = fullBox("stsd", 0, 0, ints(1), entry);

        // stts: run-length of DTS deltas
        List<long[]> runs = new ArrayList<>();
        for (int i = 0; i < samples.size(); i++) {
            long delta;
            if (i + 1 < samples.size()) delta = samples.get(i + 1).dts - samples.get(i).dts;
            else delta = runs.isEmpty() ? 1024 : runs.get(runs.size() - 1)[1];
            if (delta <= 0) delta = 1;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == delta) runs.get(runs.size() - 1)[0]++;
            else runs.add(new long[]{1, delta});
        }
        ByteArrayOutputStream sttsB = new ByteArrayOutputStream();
        DataOutputStream sttsD = new DataOutputStream(sttsB);
        sttsD.writeInt(runs.size());
        for (long[] r : runs) { sttsD.writeInt((int) r[0]); sttsD.writeInt((int) r[1]); }
        sttsD.flush();
        byte[] stts = fullBox("stts", 0, 0, sttsB.toByteArray());

        // stss (video keyframes) + ctts (composition offsets)
        byte[] stss = new byte[0], ctts = new byte[0];
        if (video) {
            List<Integer> keys = new ArrayList<>();
            for (int i = 0; i < samples.size(); i++) if (samples.get(i).key) keys.add(i + 1);
            if (!keys.isEmpty() && keys.size() < samples.size()) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                DataOutputStream d = new DataOutputStream(b);
                d.writeInt(keys.size());
                for (int k : keys) d.writeInt(k);
                d.flush();
                stss = fullBox("stss", 0, 0, b.toByteArray());
            }
            List<long[]> cruns = new ArrayList<>();
            boolean anyCto = false;
            for (Sample s : samples) {
                long cto = Math.max(0, s.pts - s.dts);
                if (cto != 0) anyCto = true;
                if (!cruns.isEmpty() && cruns.get(cruns.size() - 1)[1] == cto) cruns.get(cruns.size() - 1)[0]++;
                else cruns.add(new long[]{1, cto});
            }
            if (anyCto) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                DataOutputStream d = new DataOutputStream(b);
                d.writeInt(cruns.size());
                for (long[] r : cruns) { d.writeInt((int) r[0]); d.writeInt((int) r[1]); }
                d.flush();
                ctts = fullBox("ctts", 0, 0, b.toByteArray());
            }
        }

        // stsc: samples per chunk runs
        List<long[]> scruns = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            long per = chunks.get(i)[1] - chunks.get(i)[0];
            if (!scruns.isEmpty() && scruns.get(scruns.size() - 1)[1] == per) continue;
            scruns.add(new long[]{i + 1, per});
        }
        ByteArrayOutputStream stscB = new ByteArrayOutputStream();
        DataOutputStream stscD = new DataOutputStream(stscB);
        stscD.writeInt(scruns.size());
        for (long[] r : scruns) {
            stscD.writeInt((int) r[0]); stscD.writeInt((int) r[1]); stscD.writeInt(1);
        }
        stscD.flush();
        byte[] stsc = fullBox("stsc", 0, 0, stscB.toByteArray());

        // stsz
        ByteArrayOutputStream stszB = new ByteArrayOutputStream();
        DataOutputStream stszD = new DataOutputStream(stszB);
        stszD.writeInt(0); stszD.writeInt(samples.size());
        for (Sample s : samples) stszD.writeInt(s.size);
        stszD.flush();
        byte[] stsz = fullBox("stsz", 0, 0, stszB.toByteArray());

        // stco / co64
        boolean big = false;
        for (long o : chunkOff) if (o > 0xffffffffL) big = true;
        ByteArrayOutputStream stcoB = new ByteArrayOutputStream();
        DataOutputStream stcoD = new DataOutputStream(stcoB);
        stcoD.writeInt(chunkOff.length);
        for (long o : chunkOff) { if (big) stcoD.writeLong(o); else stcoD.writeInt((int) o); }
        stcoD.flush();
        byte[] stco = fullBox(big ? "co64" : "stco", 0, 0, stcoB.toByteArray());

        return box("stbl", stsd, stts, stss, ctts, stsc, stsz, stco);
    }
}
