package com.hamonsoft.netismaker.contract;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 부분 패치 zip 고정 입력(worker-rs/contract/patch-fixtures/*) 생성기. 파일은 한 번 만들어 커밋한다 — 압축 바이트와
 * ZipEntry.setTime(기본 시간대)이 PC·JDK마다 달라 CI에서 다시 만들면 흔들리기 때문이다. 그래서 평소(CI 포함)에는 아무것도
 * 쓰지 않고 {@code -Dcontract.fixtures=true}일 때만 (다시) 쓴다. 기대값 시험은 커밋된 파일을 읽어 기대값만 계산한다.
 *
 * 다시 만들기: ./gradlew test --tests '*WorkerRsPatchScanCasesTest' -Dcontract.fixtures=true -Dcontract.update=true --no-daemon
 *
 * 손으로 바이트를 조립하는 파일(STORED+data descriptor, CRC·크기 깨짐, EUC-KR 이름, zip64)은 아래 {@link Raw}가 만든다.
 * 이름은 모두 지어낸 것이다.
 */
final class PatchFixtureGenerator {

    static final Path DIR = Path.of("worker-rs", "contract", "patch-fixtures");

    static final long T1 = 1_700_000_000_000L;
    static final long T2 = 1_750_000_000_000L;

    private PatchFixtureGenerator() {
    }

    static boolean enabled() {
        return Boolean.parseBoolean(System.getProperty("contract.fixtures", "false"));
    }

    /** 고정 입력 파일 이름 → 바이트. 이 목록이 곧 시험이 요구하는 파일 목록이다. */
    static Map<String, byte[]> build() throws IOException {
        Map<String, byte[]> f = new LinkedHashMap<>();

        // ---- 단일 ----
        f.put("single.war", zip(T1, e(
                "index.jsp", "<html>hi</html>",
                "WEB-INF/", null,
                "WEB-INF/web.xml", "<web-app/>",
                "WEB-INF/lib/a.jar", jarAB(T1),
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n",
                "META-INF/maven/g/a/pom.xml", "<project/>")));
        f.put("single.jar", zip(T1, e(
                "app/Main.class", "main-bytes",
                "app/util/Helper.class", "helper-bytes",
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")));
        byte[] app1 = zip(T1, e("index.jsp", "one", "WEB-INF/web.xml", "<web-app id=\"1\"/>"));
        byte[] app2 = zip(T1, e("index.jsp", "two", "WEB-INF/web.xml", "<web-app id=\"2\"/>"));
        f.put("bundle.zip", zip(T1, e("app1.war", app1, "sub/app2.war", app2, "readme.txt", "bundle readme")));

        // ---- 중첩 jar ----
        f.put("nested-time-a.war", zip(T1, e("WEB-INF/lib/x.jar", jarAB(T1))));
        f.put("nested-time-b.war", zip(T1, e("WEB-INF/lib/x.jar", jarAB(T2))));
        f.put("nested-diff-a.war", zip(T1, e("WEB-INF/lib/x.jar", zip(T1, e("p/A.class", "1", "p/B.class", "2")))));
        f.put("nested-diff-b.war", zip(T1, e("WEB-INF/lib/x.jar", zip(T1, e("p/A.class", "1", "p/B.class", "3")))));
        byte[] dupJar = renameInZip(zip(T1, e("p/A.class", "1", "p/B.class", "2")), "p/B.class", "p/A.class");
        f.put("nested-dup.war", zip(T1, e("WEB-INF/lib/x.jar", dupJar)));
        byte[] prefixedJar = concat("#!/bin/sh\nexec java -jar \"$0\"\n".getBytes(StandardCharsets.UTF_8), jarAB(T1));
        f.put("nested-prefixed.war", zip(T1, e("WEB-INF/lib/x.jar", prefixedJar)));
        byte[] emptyZip = emptyZip();
        f.put("nested-empty.war", zip(T1, e("WEB-INF/lib/x.jar", emptyZip)));
        byte[] notZip = "this is not a zip file\n".getBytes(StandardCharsets.UTF_8);
        f.put("nested-notzip.war", zip(T1, e("WEB-INF/lib/x.jar", notZip)));
        byte[] allIgnoredJar = zip(T1, e("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n", "META-INF/maven/g/a/pom.xml", "<project/>"));
        f.put("nested-allignored.war", zip(T1, e("WEB-INF/lib/x.jar", allIgnoredJar)));
        String big = "abcdefghij".repeat(3000);
        byte[] ddJar = zip(T1, e("p/Big.class", big, "p/Small.class", "s"));   // JDK ZipOutputStream 기본: DEFLATED + data descriptor
        f.put("nested-dd.war", zip(T1, e("WEB-INF/lib/x.jar", ddJar)));
        byte[] storedDdJar = Raw.archive(false, Raw.storedDd("p/A.class", "stored-a"), Raw.storedDd("p/B.class", "stored-b"));
        f.put("nested-stored-dd.war", zip(T1, e("WEB-INF/lib/x.jar", storedDdJar)));
        byte[] badCrcJar = Raw.archive(false, Raw.deflatedBadCrc("p/A.class", big), Raw.deflated("p/B.class", "b"));
        f.put("nested-badcrc.war", zip(T1, e("WEB-INF/lib/x.jar", badCrcJar)));
        byte[] badSizeJar = Raw.archive(false, Raw.deflatedDdBadSize("p/A.class", big), Raw.deflated("p/B.class", "b"));
        f.put("nested-badsize.war", zip(T1, e("WEB-INF/lib/x.jar", badSizeJar)));

        // 같은 중첩 jar를 바깥 없이도 ZipInputStream으로 읽어 본다(zip-read.json의 stream)
        f.put("inner-dd.jar", ddJar);
        f.put("inner-stored-dd.jar", storedDdJar);
        f.put("inner-badcrc.jar", badCrcJar);
        f.put("inner-badsize.jar", badSizeJar);
        f.put("inner-prefixed.jar", prefixedJar);
        f.put("inner-empty.jar", emptyZip);
        f.put("inner-dup.jar", dupJar);

        // ---- 실패 ----
        f.put("overlap.war", renameInZip(zip(T1, e("a.txt", "first", "b.txt", "second")), "b.txt", "a.txt"));
        f.put("case.war", zip(T1, e("Dir/A.txt", "upper", "dir/a.txt", "lower")));
        f.put("dotdot.war", zip(T1, e("ok.txt", "ok", "../x", "escape")));
        f.put("abs.war", zip(T1, e("ok.txt", "ok", "/x", "abs")));
        f.put("abs-drive.war", zip(T1, e("ok.txt", "ok", "C:x", "drive")));
        f.put("dupwar.zip", zip(T1, e("a/app.war", app1, "b/app.war", app2)));
        f.put("x.tar.gz", new byte[] {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, 3, 'x', 'y'});
        f.put("x.txt", "plain text, unsupported extension\n".getBytes(StandardCharsets.UTF_8));
        f.put("notzip.jar", "not a zip at all\n".getBytes(StandardCharsets.UTF_8));

        // ---- 경계 ----
        byte[] outerPlain = zip(T1, e("index.jsp", "prefixed-outer", "WEB-INF/web.xml", "<web-app/>"));
        f.put("outer-prefixed.war", concat("PREFIX-BYTES-BEFORE-ZIP\n".getBytes(StandardCharsets.UTF_8), outerPlain));
        f.put("outer-empty.zip", emptyZip());
        Charset euckr = Charset.forName("EUC-KR");
        f.put("name-euckr.war", Raw.archive(false,
                Raw.plain("ok.txt".getBytes(StandardCharsets.UTF_8), "ok", 0),
                Raw.plain("dir/한글.txt".getBytes(euckr), "korean-name", 0)));
        f.put("utf16-order.war", zip(T1, e("aＡ.txt", "fullwidth", "a😀.txt", "emoji", "a.txt", "ascii")));
        f.put("zip64.war", Raw.archive(true,
                Raw.plain("index.jsp".getBytes(StandardCharsets.UTF_8), "zip64-index", 0),
                Raw.plain("WEB-INF/web.xml".getBytes(StandardCharsets.UTF_8), "<web-app/>", 0)));
        return f;
    }

    static void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        for (Map.Entry<String, byte[]> en : build().entrySet()) {
            Files.write(dir.resolve(en.getKey()), en.getValue());
        }
    }

    // ================= 보통 zip(JDK ZipOutputStream) =================

    /** 항목 목록 — 값이 null이면 디렉터리 항목. 짝수 길이 (이름, 내용[String|byte[]|null]) 나열. */
    private static Map<String, byte[]> e(Object... kv) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            Object v = kv[i + 1];
            byte[] b = v == null ? new byte[0] : v instanceof byte[] ? (byte[]) v : ((String) v).getBytes(StandardCharsets.UTF_8);
            m.put((String) kv[i], b);
        }
        return m;
    }

    private static byte[] zip(long time, Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> en : entries.entrySet()) {
                ZipEntry ze = new ZipEntry(en.getKey());
                ze.setTime(time);
                zos.putNextEntry(ze);
                if (!en.getKey().endsWith("/")) {
                    zos.write(en.getValue());
                }
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] jarAB(long time) throws IOException {
        return zip(time, e("p/A.class", "class-a", "p/B.class", "class-b", "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n"));
    }

    private static byte[] emptyZip() {
        ByteBuffer b = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0x06054b50);
        return b.array();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    /** 같은 길이의 이름으로 바꿔 쓴다(로컬 헤더 + 중앙 디렉터리 양쪽) — 같은 이름의 항목이 둘 든 zip을 만든다. */
    private static byte[] renameInZip(byte[] zip, String from, String to) {
        byte[] fb = from.getBytes(StandardCharsets.UTF_8);
        byte[] tb = to.getBytes(StandardCharsets.UTF_8);
        if (fb.length != tb.length) {
            throw new IllegalArgumentException("이름 길이가 다르다");
        }
        byte[] out = zip.clone();
        int replaced = 0;
        for (int i = 0; i + fb.length <= out.length; i++) {
            if (java.util.Arrays.equals(out, i, i + fb.length, fb, 0, fb.length)) {
                System.arraycopy(tb, 0, out, i, tb.length);
                replaced++;
            }
        }
        if (replaced < 2) {
            throw new IllegalStateException("이름을 두 곳에서 못 찾았다: " + from);
        }
        return out;
    }

    // ================= 손으로 조립하는 zip =================

    /** 필요한 만큼만 구현한 zip 조립기. 시각은 2024-01-01 12:00:00 고정. */
    static final class Raw {
        static final int DOS_TIME = 0x6000;
        static final int DOS_DATE = ((2024 - 1980) << 9) | (1 << 5) | 1;

        final byte[] name;
        final int method;
        final int flags;
        final long localCrc;
        final long localCsize;
        final long localUsize;
        final byte[] data;          // 저장되는 바이트(압축본 또는 원본)
        final byte[] descriptor;    // null이면 없음
        final long centralCrc;
        final long centralCsize;
        final long centralUsize;

        Raw(byte[] name, int method, int flags, long localCrc, long localCsize, long localUsize, byte[] data,
                byte[] descriptor, long centralCrc, long centralCsize, long centralUsize) {
            this.name = name;
            this.method = method;
            this.flags = flags;
            this.localCrc = localCrc;
            this.localCsize = localCsize;
            this.localUsize = localUsize;
            this.data = data;
            this.descriptor = descriptor;
            this.centralCrc = centralCrc;
            this.centralCsize = centralCsize;
            this.centralUsize = centralUsize;
        }

        static long crc(byte[] b) {
            CRC32 c = new CRC32();
            c.update(b);
            return c.getValue();
        }

        static byte[] deflate(byte[] raw) {
            Deflater d = new Deflater(6, true);
            d.setInput(raw);
            d.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!d.finished()) {
                out.write(buf, 0, d.deflate(buf));
            }
            d.end();
            return out.toByteArray();
        }

        static byte[] descriptor(long crc, long csize, long usize) {
            ByteBuffer b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(0x08074b50).putInt((int) crc).putInt((int) csize).putInt((int) usize);
            return b.array();
        }

        /** 이름 바이트·flags를 직접 정하는 STORED 항목(CRC·크기 정상, data descriptor 없음). */
        static Raw plain(byte[] name, String content, int flags) {
            byte[] c = content.getBytes(StandardCharsets.UTF_8);
            return new Raw(name, 0, flags, crc(c), c.length, c.length, c, null, crc(c), c.length, c.length);
        }

        static Raw deflated(String name, String content) {
            byte[] c = content.getBytes(StandardCharsets.UTF_8);
            byte[] z = deflate(c);
            return new Raw(name.getBytes(StandardCharsets.UTF_8), 8, 0, crc(c), z.length, c.length, z, null,
                    crc(c), z.length, c.length);
        }

        /** STORED + 일반 flag 3(data descriptor) — 로컬 헤더의 CRC·크기는 0이고 크기는 뒤 descriptor에만 있다. */
        static Raw storedDd(String name, String content) {
            byte[] c = content.getBytes(StandardCharsets.UTF_8);
            return new Raw(name.getBytes(StandardCharsets.UTF_8), 0, 8, 0, 0, 0, c,
                    descriptor(crc(c), c.length, c.length), crc(c), c.length, c.length);
        }

        /** DEFLATED, 로컬 헤더에 크기·CRC가 있지만 CRC 값이 틀리다(중앙 디렉터리도 같은 틀린 값). */
        static Raw deflatedBadCrc(String name, String content) {
            byte[] c = content.getBytes(StandardCharsets.UTF_8);
            byte[] z = deflate(c);
            long bad = crc(c) ^ 0xFFFFFFFFL;
            return new Raw(name.getBytes(StandardCharsets.UTF_8), 8, 0, bad, z.length, c.length, z, null,
                    bad, z.length, c.length);
        }

        /** DEFLATED + data descriptor, descriptor의 크기 둘이 틀리다(CRC는 맞음, 중앙 디렉터리는 맞는 값). */
        static Raw deflatedDdBadSize(String name, String content) {
            byte[] c = content.getBytes(StandardCharsets.UTF_8);
            byte[] z = deflate(c);
            return new Raw(name.getBytes(StandardCharsets.UTF_8), 8, 8, 0, 0, 0, z,
                    descriptor(crc(c), z.length + 7, c.length + 7), crc(c), z.length, c.length);
        }

        private static final long M32 = 0xFFFFFFFFL;

        /** zip64면 모든 항목의 크기를 zip64 extra에 두고(필드는 0xFFFFFFFF) 끝에 zip64 EOCD·locator를 붙인다. */
        static byte[] archive(boolean zip64, Raw... entries) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            List<Long> offsets = new ArrayList<>();
            for (Raw r : entries) {
                offsets.add((long) out.size());
                byte[] extra = zip64 ? zip64Extra(r.localUsize, r.localCsize) : new byte[0];
                ByteBuffer h = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
                h.putInt(0x04034b50).putShort((short) (zip64 ? 45 : 20)).putShort((short) r.flags).putShort((short) r.method)
                        .putShort((short) DOS_TIME).putShort((short) DOS_DATE)
                        .putInt((int) r.localCrc).putInt((int) (zip64 ? M32 : r.localCsize)).putInt((int) (zip64 ? M32 : r.localUsize))
                        .putShort((short) r.name.length).putShort((short) extra.length);
                out.writeBytes(h.array());
                out.writeBytes(r.name);
                out.writeBytes(extra);
                out.writeBytes(r.data);
                if (r.descriptor != null) {
                    out.writeBytes(r.descriptor);
                }
            }
            long cenOff = out.size();
            for (int i = 0; i < entries.length; i++) {
                Raw r = entries[i];
                byte[] extra = zip64 ? zip64Extra(r.centralUsize, r.centralCsize) : new byte[0];
                ByteBuffer h = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
                h.putInt(0x02014b50).putShort((short) (zip64 ? 45 : 20)).putShort((short) (zip64 ? 45 : 20))
                        .putShort((short) r.flags).putShort((short) r.method).putShort((short) DOS_TIME).putShort((short) DOS_DATE)
                        .putInt((int) r.centralCrc).putInt((int) (zip64 ? M32 : r.centralCsize)).putInt((int) (zip64 ? M32 : r.centralUsize))
                        .putShort((short) r.name.length).putShort((short) extra.length).putShort((short) 0)
                        .putShort((short) 0).putShort((short) 0).putInt(0).putInt(offsets.get(i).intValue());
                out.writeBytes(h.array());
                out.writeBytes(r.name);
                out.writeBytes(extra);
            }
            long cenSize = out.size() - cenOff;
            if (zip64) {
                long z64Off = out.size();
                ByteBuffer z = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
                z.putInt(0x06064b50).putLong(44).putShort((short) 45).putShort((short) 45).putInt(0).putInt(0)
                        .putLong(entries.length).putLong(entries.length).putLong(cenSize).putLong(cenOff);
                out.writeBytes(z.array());
                ByteBuffer loc = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
                loc.putInt(0x07064b50).putInt(0).putLong(z64Off).putInt(1);
                out.writeBytes(loc.array());
            }
            ByteBuffer end = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
            end.putInt(0x06054b50).putShort((short) 0).putShort((short) 0)
                    .putShort((short) (zip64 ? 0xFFFF : entries.length)).putShort((short) (zip64 ? 0xFFFF : entries.length))
                    .putInt((int) (zip64 ? M32 : cenSize)).putInt((int) (zip64 ? M32 : cenOff)).putShort((short) 0);
            out.writeBytes(end.array());
            return out.toByteArray();
        }

        private static byte[] zip64Extra(long usize, long csize) {
            ByteBuffer b = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
            b.putShort((short) 0x0001).putShort((short) 16).putLong(usize).putLong(csize);
            return b.array();
        }
    }
}
