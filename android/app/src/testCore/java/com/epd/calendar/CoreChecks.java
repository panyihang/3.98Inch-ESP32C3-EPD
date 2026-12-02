package com.epd.calendar;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;

public final class CoreChecks {
    private static final int BLACK = 0xff000000, WHITE = 0xffffffff;
    private static final int YELLOW = 0xffffff00, RED = 0xffff0000;

    public static void main(String[] args) throws Exception {
        frames();
        configuration();
        wifiScan();
        pixels();
        upload();
        System.out.println("BLE frames, configuration, Wi-Fi scan, 2bpp packing, diffusion and upload checks passed.");
    }

    private static void frames() {
        byte[] crcInput = "123456789".getBytes(StandardCharsets.US_ASCII);
        check(Protocol.crc16(crcInput, crcInput.length) == 0x29b1, "CRC16/CCITT");
        check(PhotoCodec.crc32(crcInput) == 0xcbf43926, "CRC32/IEEE");
        int seq = 0x8145;
        byte[] payload = {0, 0x45, 0x50, 0x01, 0x09};
        byte[] frame = Protocol.encode(0x81, seq, payload);
        check(HexFormat.of().formatHex(Arrays.copyOf(frame, 8)).equals("4550018145810500"), "frame header");
        for (int i = 0; i <= frame.length; i++) {
            Protocol.Decoder decoder = new Protocol.Decoder();
            ArrayList<Protocol.Frame> received = new ArrayList<>();
            decoder.accept(Arrays.copyOfRange(frame, 0, i), received::add);
            decoder.accept(Arrays.copyOfRange(frame, i, frame.length), received::add);
            check(received.size() == 1 && received.get(0).sequence() == seq
                    && Arrays.equals(received.get(0).payload(), payload), "split notification " + i);
        }
        Protocol.Decoder decoder = new Protocol.Decoder();
        ArrayList<Protocol.Frame> received = new ArrayList<>();
        byte[] corrupt = Protocol.encode(0x85, 12, new byte[]{0, 1});
        corrupt[corrupt.length - 1] ^= 1;
        ByteBuffer bytes = Protocol.bytes(corrupt.length + frame.length * 2 + 2);
        decoder.accept(bytes.put((byte) 9).put((byte) 0x45).put(corrupt).put(frame).put(frame).array(),
                received::add);
        check(received.size() == 2 && received.get(1).type() == 0x81, "CRC and magic resynchronization");
    }

    private static void configuration() throws IOException {
        byte[] wifi = Protocol.wifiCredentials("墨屏", "");
        check(wifi[0] == 6 && wifi[1] == 0 && wifi.length == 8, "UTF-8 SSID bytes");
        check(Protocol.wifiCredentials("x".repeat(32), "x".repeat(64)).length == 98, "maximum Wi-Fi payload");
        fails(IllegalArgumentException.class, () -> Protocol.wifiCredentials("x", "a\nb"));
        fails(IllegalArgumentException.class, () -> Protocol.wifiCredentials("墨".repeat(11), ""));
        check(Protocol.todayPlan("墨".repeat(10)).length == 30, "plan size limit");
        fails(IllegalArgumentException.class, () -> Protocol.todayPlan("墨".repeat(11)));
        check(Protocol.read(Protocol.location(-90, 180), 8).getInt() == -900_000_000,
                "signed little-endian latitude");
        check(Arrays.equals(Protocol.timezone("Asia/Shanghai"),
                "Asia/Shanghai".getBytes(StandardCharsets.US_ASCII)), "timezone byte encoding");
        check(Arrays.equals(Protocol.timezone("UTC+08:00"), "UTC+08:00".getBytes(StandardCharsets.US_ASCII)),
                "explicit UTC offset");
        fails(IllegalArgumentException.class, () -> Protocol.timezone("Asia//Shanghai"));
        String host = "sample.xy.qweatherapi.com";
        byte[] weather = Protocol.qweatherCredentials(" https://SAMPLE.xy.qweatherapi.com/ ", "key123_-");
        check((weather[0] & 0xff) == host.length()
                && new String(weather, 1, host.length(), StandardCharsets.US_ASCII).equals(host)
                && new String(weather, host.length() + 1, 8, StandardCharsets.US_ASCII).equals("key123_-"),
                "QWeather credentials encoding");
        check(Protocol.qweatherCredentials("", "").length == 0, "clear QWeather credentials");
        fails(IllegalArgumentException.class, () -> Protocol.qweatherCredentials("www.qweather.com", "key"));
        fails(IllegalArgumentException.class, () -> Protocol.qweatherCredentials(host + "/path", "key"));
        fails(IllegalArgumentException.class, () -> Protocol.qweatherCredentials(host, "abc\r\nkey:1"));

        byte[] zone = "Asia/Shanghai".getBytes(StandardCharsets.UTF_8);
        byte[] plan = "开会".getBytes(StandardCharsets.UTF_8);
        ByteBuffer payload = Protocol.bytes(29 + 2 + zone.length + plan.length + 14 + 1);
        payload.put(new byte[]{1, 2, 3, 1, 0b11111, 20, 6});
        payload.putInt(900).putInt(-12_345).putInt(23_456).putShort((short) -33).putLong(1_700_000_000);
        payload.put((byte) zone.length).put(zone).put((byte) plan.length).put(plan);
        payload.put((byte) 1).put((byte) 2).putInt(0x81828384).putInt(PhotoCodec.BYTE_COUNT).putInt(9876);
        payload.put((byte) 0x0f);
        Protocol.Info details = Protocol.info(payload.array());
        check(details.mode() == 2 && details.rotation() == 3 && details.slot() == 1
                && details.wifiConnected() && details.wifiSaved() && details.weatherStale()
                && details.refreshSeconds() == 900 && details.latitudeE7() == -12_345
                && details.temperatureC10() == -33 && details.timezone().equals("Asia/Shanghai")
                && details.plan().equals("开会") && details.uploadActive() && details.uploadSlot() == 2
                && details.uploadId() == 0x81828384 && details.uploadOffset() == 9876
                && details.experimentalColorGray() && details.fastCalendarClock()
                && details.clockEnabled() && details.clockSeconds(), "GET_INFO settings extension");
        check(!details.refreshStatusSupported() && !details.refreshBusy(), "legacy refresh flags");
        payload.put(4, (byte) 0x60);
        details = Protocol.info(payload.array());
        check(details.refreshStatusSupported() && details.refreshBusy() && !details.refreshFailed(),
                "refresh running or queued");
        payload.put(4, (byte) 0xa0);
        details = Protocol.info(payload.array());
        check(!details.refreshBusy() && details.refreshFailed(), "refresh failed");
        Protocol.Info legacy = Protocol.info(Arrays.copyOf(payload.array(), payload.capacity() - 1));
        check(!legacy.displayExperimentsSupported() && !legacy.experimentalColorGray(),
                "legacy GET_INFO without settings extension");
        fails(IOException.class, () -> Protocol.info(Arrays.copyOf(payload.array(), payload.capacity() - 2)));
        int settings = payload.capacity() - 1;
        check(!details.clockPageSupported(), "older firmware still labels mode 3 as status");
        payload.put(1, (byte) 3);
        payload.put(settings, (byte) 0x30);
        details = Protocol.info(payload.array());
        check(details.mode() == 3 && details.clockPageSupported() && details.fastClockPage()
                && !details.fastCalendarClock(), "clock page fast refresh is independent of calendar settings");
        payload.put(settings, (byte) 0x12);
        details = Protocol.info(payload.array());
        check(details.clockPageSupported() && !details.fastClockPage() && details.fastCalendarClock(),
                "clock page fast refresh can be disabled separately");
        payload.put(settings, (byte) 0x20);
        fails(IOException.class, () -> Protocol.info(payload.array()));
        check(Arrays.equals(Protocol.displayExperiments(true, true, true, true),
                new byte[]{1, 1, 1, 1}), "display experiment flags");
        check(Arrays.equals(Protocol.displayExperiments(false, true, true, false),
                new byte[]{0, 1, 1, 0}), "clock default uses partial refresh without seconds");
        fails(IllegalArgumentException.class, () -> Protocol.displayExperiments(false, false, false, true));
        fails(IllegalArgumentException.class, () -> Protocol.displayExperiments(false, false, true, true));
        check(Arrays.equals(Protocol.displayExperiments(false, false, true, false),
                new byte[]{0, 0, 1, 0}), "experimental features default off");
    }

    private static void wifiScan() throws IOException {
        check(Protocol.wifiScanId(new byte[]{0x23, 0x01}) == 0x0123, "scan ID byte order");
        check(Arrays.equals(Protocol.wifiScanRequest(0xbeef, 5),
                new byte[]{(byte) 0xef, (byte) 0xbe, 5}), "scan page offset");
        check(Protocol.wifiScanPage(new byte[4], 0).state() == Protocol.SCAN_RUNNING, "scan pending");
        check(Protocol.wifiScanPage(new byte[]{1, 0, 0, 0}, 0).networks().isEmpty(), "no networks");
        check(Protocol.wifiScanPage(new byte[]{2, 0, 0, 0}, 0).state() == Protocol.SCAN_FAILED, "scan failed");

        byte[] name = "路由器".getBytes(StandardCharsets.UTF_8);
        byte[] rawName = {(byte) 0x81, (byte) 0xdf};
        ByteBuffer data = Protocol.bytes(4 + 6 + name.length + rawName.length);
        data.put(new byte[]{1, 7, 5, 2}).put((byte) name.length).put((byte) -43)
                .put((byte) Protocol.NETWORK_PASSWORD).put(name)
                .put((byte) rawName.length).put((byte) -71).put((byte) Protocol.NETWORK_OPEN).put(rawName);
        Protocol.WifiScanPage page = Protocol.wifiScanPage(data.array(), 5);
        check(page.total() == 7 && page.networks().size() == 2, "last scan page");
        check(page.networks().get(0).displayName().equals("路由器")
                && page.networks().get(0).rssi() == -43, "SSID and signed RSSI");
        Protocol.WifiNetwork raw = page.networks().get(1);
        check(raw.displayName().equals("SSID 0x81df") && raw.security() == Protocol.NETWORK_OPEN,
                "non-UTF-8 SSID label");
        check(Arrays.equals(Protocol.wifiCredentials(raw.ssid(), ""),
                new byte[]{2, 0, (byte) 0x81, (byte) 0xdf}), "use original SSID bytes");

        fails(IOException.class, () -> Protocol.wifiScanPage(data.array(), 0));
        fails(IOException.class, () -> Protocol.wifiScanPage(Arrays.copyOf(data.array(), data.capacity() - 1), 5));
        fails(IOException.class, () -> Protocol.wifiScanPage(new byte[]{1, 20, 0, 0}, 0));
    }

    private static void pixels() {
        int right = PhotoCodec.WIDTH - 1;
        int bottom = PhotoCodec.WIDTH * (PhotoCodec.HEIGHT - 1);
        int[][] physicalCorners = {{0, right, bottom, bottom + right},
                {bottom, 0, bottom + right, right},
                {bottom + right, bottom, right, 0},
                {right, bottom + right, 0, bottom}};
        int[] corners = {BLACK, WHITE, YELLOW, RED};
        for (int rotation = 0; rotation < 4; rotation++) {
            int w = PhotoCodec.logicalWidth(rotation), h = PhotoCodec.logicalHeight(rotation);
            int[] pixels = new int[w * h];
            Arrays.fill(pixels, WHITE);
            pixels[0] = BLACK;
            pixels[w - 1] = WHITE;
            pixels[(h - 1) * w] = YELLOW;
            pixels[w * h - 1] = RED;
            PhotoCodec.Result result = PhotoCodec.convert(pixels, rotation, PhotoCodec.Dither.NONE);
            check(result.packed().length == 105984, "full photo size");
            for (int color = 0; color < corners.length; color++) {
                int offset = physicalCorners[rotation][color];
                int actual = (result.packed()[offset / 4] >>> (6 - 2 * (offset % 4))) & 3;
                check(actual == color, "physical corner " + rotation + "/" + color);
            }
            check(Arrays.equals(pixels, PhotoCodec.unpackPreview(result.packed(), rotation)), "preview round trip");
        }
        int[] pixels = new int[PhotoCodec.WIDTH * PhotoCodec.HEIGHT];
        Arrays.fill(pixels, 0xff808080);
        System.arraycopy(corners, 0, pixels, 0, corners.length);
        PhotoCodec.Result plain = PhotoCodec.convert(pixels, 0, PhotoCodec.Dither.NONE);
        check((plain.packed()[0] & 255) == 0x1b, "MSB-first palette codes");
        PhotoCodec.Result floyd = PhotoCodec.convert(pixels, 0, PhotoCodec.Dither.FLOYD_STEINBERG);
        PhotoCodec.Result atkinson = PhotoCodec.convert(pixels, 0, PhotoCodec.Dither.ATKINSON);
        check(!Arrays.equals(plain.packed(), floyd.packed()), "Floyd–Steinberg propagates error");
        check(!Arrays.equals(plain.packed(), atkinson.packed()), "Atkinson propagates error");
        check(!Arrays.equals(atkinson.packed(), floyd.packed()), "algorithms produce distinct patterns");
        check(Arrays.equals(floyd.preview(), PhotoCodec.unpackPreview(floyd.packed(), 0)),
                "dither preview matches uploaded pixels");
        int[][] swatches = {
                {0xff000000, 0xffffffff, 0xffffff00, 0xffff0000},
                {0xff898989, 0xffe0a140, 0xffcf4544, 0xfff1d4c8}
        };
        for (int[] swatch : swatches) {
            byte[] reference = null;
            for (int rotation = 0; rotation < 4; rotation++) {
                int width = PhotoCodec.logicalWidth(rotation);
                int height = PhotoCodec.logicalHeight(rotation);
                int[] input = new int[width * height];
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        int physical = PhotoCodec.physicalPixelIndex(x, y, rotation);
                        int px = physical % PhotoCodec.WIDTH, py = physical / PhotoCodec.WIDTH;
                        input[y * width + x] = swatch[(px + py) & 3];
                    }
                }
                PhotoCodec.Result calibrated = PhotoCodec.convert(input, rotation,
                        PhotoCodec.Dither.R39_EXPERIMENT);
                PhotoCodec.Result baseline = PhotoCodec.convert(input, rotation, PhotoCodec.Dither.NONE);
                check(calibrated.packed().length == 211968, "native colour index length");
                check(Arrays.equals(calibrated.preview(),
                        PhotoCodec.unpackPreview(calibrated.packed(), rotation)), "R39 preview orientation");
                check(!Arrays.equals(calibrated.packed(), baseline.packed()), "R39 measured-pair mixing differs");
                if (reference == null) reference = calibrated.packed();
                else check(Arrays.equals(reference, calibrated.packed()),
                        "R39 dot texture follows physical axes at all rotations");
            }
        }
        int[] measuredMix = new int[PhotoCodec.WIDTH * PhotoCodec.HEIGHT];
        Arrays.fill(measuredMix, R39Photo.PALETTE[2]);
        byte[] image = PhotoCodec.convert(measuredMix, 0, PhotoCodec.Dither.R39_EXPERIMENT).packed();
        byte[] baseline = PhotoCodec.convert(measuredMix, 0, PhotoCodec.Dither.NONE).packed();
        check(!Arrays.equals(image, baseline), "measured R39 pair applies inverse coverage");
        int pink = 0;
        for (byte packed : image) {
            if ((packed & 15) == 2) pink++;
            if (((packed & 255) >>> 4) == 2) pink++;
        }
        check(pink == image.length * 2, "native R39 pink recipe survives encoding");
        measuredMix[1] = R39Photo.PALETTE[13];
        byte[] single = PhotoCodec.convert(measuredMix, 0, PhotoCodec.Dither.R39_EXPERIMENT).packed();
        check((single[0] & 255) == 0x2d, "adjacent native pixels use different palette indices");
        byte[] legacy = new byte[R39Photo.LEGACY_BYTES];
        legacy[0] = 0x2d;
        int[] oldPreview = PhotoCodec.unpackPreview(legacy, 0);
        check(oldPreview[0] == R39Photo.PALETTE[2] &&
                oldPreview[3] == R39Photo.PALETTE[2] && oldPreview[4] == R39Photo.PALETTE[13],
                "existing 4×4 colour images still decode");
    }

    private static void upload() throws Exception {
        byte[] image = new byte[PhotoCodec.BYTE_COUNT];
        for (int i = 0; i < image.length; i++) image[i] = (byte) (i ^ i >>> 8);
        PhotoTransfer.Job job = new PhotoTransfer.Job("00:12:34:56:78:9A", 2, 0xab1289ff, 0, image);
        for (int size : new int[]{20, 253, 512}) {
            FakeDevice gadget = new FakeDevice(job, size, 163);
            check(PhotoTransfer.upload(gadget, job, () -> false, (offset, committing) -> {}),
                    "finish upload with attribute size " + size);
            check(gadget.committed && gadget.firstOffset == 163, "resume from confirmed offset");
        }
        FakeDevice broken = new FakeDevice(job, 253, 0);
        broken.failOnce = true;
        fails(IOException.class, () -> PhotoTransfer.upload(broken, job, () -> false, (n, c) -> {}));
        int progress = broken.nextOffset;
        check(progress > 0, "link dropped after acknowledged writes");
        broken.firstOffset = -1;
        check(PhotoTransfer.upload(broken, job, () -> false, (n, c) -> {})
                && broken.firstOffset == progress, "resumes after interrupted transfer");

        FakeDevice cancelled = new FakeDevice(job, 253, 0);
        check(!PhotoTransfer.upload(cancelled, job, () -> cancelled.nextOffset > 1000, (n, c) -> {})
                && cancelled.aborted && !cancelled.committed, "cancel stops and aborts");
        FakeDevice invalid = new FakeDevice(job, 253, 0);
        invalid.invalidOffset = true;
        fails(IOException.class, () -> PhotoTransfer.upload(invalid, job, () -> false, (n, c) -> {}));
        byte[] paletteMap = new byte[R39Photo.BYTES];
        Arrays.fill(paletteMap, (byte) 0x2f);
        PhotoTransfer.Job r39 = new PhotoTransfer.Job(job.address(), 0, 123, 0, paletteMap);
        FakeDevice r39Device = new FakeDevice(r39, 253, 24);
        check(PhotoTransfer.upload(r39Device, r39, () -> false, (n, c) -> {})
                && r39Device.committed, "R39 nibble upload and resume");
    }

    private static final class FakeDevice implements PhotoTransfer.Transport {
        final PhotoTransfer.Job job;
        final int size;
        final int crc;
        final byte[] buffer;
        int nextOffset;
        int firstOffset = -1;
        boolean committed;
        boolean aborted;
        boolean failOnce;
        boolean invalidOffset;

        FakeDevice(PhotoTransfer.Job job, int size, int resume) {
            this.job = job;
            this.size = size;
            buffer = new byte[job.image().length];
            crc = PhotoCodec.crc32(job.image());
            nextOffset = resume;
            System.arraycopy(job.image(), 0, buffer, 0, resume);
        }

        @Override public int attributeSize() { return size; }

        @Override public byte[] exchange(int type, byte[] payload) throws IOException {
            switch (type) {
                case Protocol.PHOTO_BEGIN -> {
                    ByteBuffer data = Protocol.read(payload, 13);
                    check(data.getInt() == job.id() && data.get() == job.slot()
                            && data.getInt() == buffer.length && data.getInt() == crc, "photo begin");
                    return Protocol.bytes(9).put((byte) job.slot()).putInt(nextOffset).putInt(buffer.length).array();
                }
                case Protocol.PHOTO_DATA -> {
                    check(payload.length + Protocol.FRAME_OVERHEAD <= size, "ATT write boundary");
                    int offset = Protocol.read(payload, payload.length).getInt();
                    check(offset == nextOffset, "ordered offset");
                    if (failOnce && offset > 1000) {
                        failOnce = false;
                        throw new IOException("simulated link interruption");
                    }
                    if (firstOffset < 0) firstOffset = offset;
                    int count = payload.length - 4;
                    System.arraycopy(payload, 4, buffer, offset, count);
                    nextOffset += count;
                    return Protocol.bytes(4).putInt(invalidOffset ? offset : nextOffset).array();
                }
                case Protocol.PHOTO_END -> {
                    check(nextOffset == buffer.length && Arrays.equals(buffer, job.image()), "image bytes");
                    check(Protocol.read(payload, 4).getInt() == crc, "photo end CRC32");
                    committed = true;
                    return Protocol.bytes(9).put((byte) job.slot()).putInt(job.id()).putInt(buffer.length).array();
                }
                case Protocol.PHOTO_ABORT -> {
                    check(payload.length == 0, "photo abort payload");
                    aborted = true;
                    return Protocol.EMPTY;
                }
                default -> throw new AssertionError("Unexpected command " + type);
            }
        }
    }

    private interface Check { void run() throws Exception; }

    private static void fails(Class<? extends Exception> type, Check task) {
        try {
            task.run();
        } catch (Exception error) {
            if (type.isInstance(error)) return;
            throw new AssertionError("Wrong exception type", error);
        }
        throw new AssertionError("Missing " + type.getSimpleName());
    }

    private static void check(boolean condition, String test) {
        if (!condition) throw new AssertionError(test);
    }
}
