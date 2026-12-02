package com.epd.calendar;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

final class Protocol {
    static final int GET_INFO = 0x01, SET_ROTATION = 0x02, SET_MODE = 0x03;
    static final int REFRESH = 0x04, NEXT_PHOTO = 0x05, SET_TIMEZONE = 0x06;
    static final int SET_LOCATION = 0x07, WIFI_SET_CREDENTIALS = 0x08, WEATHER_REFRESH = 0x09;
    static final int PHOTO_BEGIN = 0x0a, PHOTO_DATA = 0x0b, PHOTO_END = 0x0c;
    static final int PHOTO_ABORT = 0x0d, SET_TODAY_PLAN = 0x0e;
    static final int WIFI_SCAN_START = 0x0f, WIFI_SCAN_READ = 0x10, SET_QWEATHER = 0x12;
    static final int SET_DISPLAY_EXPERIMENTS = 0x13;
    static final int SET_CLOCK_PAGE_REFRESH = 0x14;
    static final int INVALID = 0x01, STATE_ERROR = 0x03, NOT_SUPPORTED = 0x04;
    static final int BUSY = 0x05;
    static final int SCAN_RUNNING = 0, SCAN_READY = 1, SCAN_FAILED = 2;
    static final int NETWORK_OPEN = 0, NETWORK_PASSWORD = 1, NETWORK_UNSUPPORTED = 2;
    static final int FRAME_OVERHEAD = 10;
    static final int MAX_PAYLOAD = 1024;
    static final byte[] EMPTY = new byte[0];
    static final byte[] CLOCK_PAGE_INFO = {1};

    static class DeviceError extends IOException {
        final int status;
        DeviceError(int status) {
            super(switch (status) {
                case 1 -> "设备拒绝了参数或图像校验失败";
                case 2 -> "设备存储写入失败";
                case 3 -> "设备当前状态无法执行此操作";
                case 4 -> "设备固件不支持此操作";
                case 5 -> "设备正在忙，请稍后重试";
                default -> "设备返回未知状态 " + status;
            });
            this.status = status;
        }
    }

    record Frame(int type, int sequence, byte[] payload) {}

    record WifiNetwork(byte[] ssid, int rssi, int security) {
        String displayName() {
            try {
                return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(ssid)).toString();
            } catch (CharacterCodingException ignored) {
                StringBuilder label = new StringBuilder("SSID 0x");
                for (byte value : ssid) {
                    label.append(Character.forDigit((value & 0xff) >>> 4, 16));
                    label.append(Character.forDigit(value & 0xf, 16));
                }
                return label.toString();
            }
        }
    }

    record WifiScanPage(int state, int total, List<WifiNetwork> networks) {}

    record Info(int mode, int rotation, int slot, int flags, int settings, long refreshSeconds,
                int latitudeE7, int longitudeE7, int temperatureC10, String timezone,
                String plan, boolean uploadActive, int uploadSlot, int uploadId, int uploadOffset) {
        boolean wifiConnected() { return (flags & 1) != 0; }
        boolean clockSynced() { return (flags & 2) != 0; }
        boolean weatherValid() { return (flags & 4) != 0; }
        boolean weatherStale() { return (flags & 8) != 0; }
        boolean wifiSaved() { return (flags & 16) != 0; }
        boolean refreshStatusSupported() { return (flags & 32) != 0; }
        boolean refreshBusy() { return refreshStatusSupported() && (flags & 64) != 0; }
        boolean refreshFailed() { return refreshStatusSupported() && (flags & 128) != 0; }
        boolean displayExperimentsSupported() { return settings >= 0; }
        boolean experimentalColorGray() { return displayExperimentsSupported() && (settings & 1) != 0; }
        boolean fastCalendarClock() { return displayExperimentsSupported() && (settings & 2) != 0; }
        boolean clockEnabled() { return displayExperimentsSupported() && (settings & 4) != 0; }
        boolean clockSeconds() { return displayExperimentsSupported() && (settings & 8) != 0; }
        boolean clockPageSupported() { return displayExperimentsSupported() && (settings & 0x10) != 0; }
        boolean fastClockPage() { return clockPageSupported() && (settings & 0x20) != 0; }
    }

    static ByteBuffer bytes(int length) {
        return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
    }

    static ByteBuffer read(byte[] data, int length) throws IOException {
        if (data.length != length) throw new IOException("设备响应长度异常");
        return ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    }

    static int crc16(byte[] data, int length) {
        int crc = 0xffff;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xff) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x1021 : 0)) & 0xffff;
            }
        }
        return crc;
    }

    static byte[] encode(int type, int sequence, byte[] payload) {
        if (payload.length > MAX_PAYLOAD) throw new IllegalArgumentException("帧过长");
        ByteBuffer frame = bytes(FRAME_OVERHEAD + payload.length);
        frame.put((byte) 0x45).put((byte) 0x50).put((byte) 1).put((byte) type);
        frame.putShort((short) sequence).putShort((short) payload.length).put(payload);
        frame.putShort((short) crc16(frame.array(), frame.position()));
        return frame.array();
    }

    static final class Decoder {
        private final byte[] pending = new byte[MAX_PAYLOAD + FRAME_OVERHEAD];
        private int size;

        void reset() { size = 0; }

        void accept(byte[] bytes, Consumer<Frame> callback) {
            for (byte value : bytes) {
                pending[size++] = value;
                drain(callback);
            }
        }

        private void drain(Consumer<Frame> callback) {
            while (size != 0) {
                if (pending[0] != 0x45 || (size >= 2 && pending[1] != 0x50)
                        || (size >= 3 && pending[2] != 1)) {
                    discard(1);
                    continue;
                }
                if (size < 8) return;
                int payloadLength = uint16(6);
                if (payloadLength > MAX_PAYLOAD) {
                    discard(1);
                    continue;
                }
                int frameLength = payloadLength + FRAME_OVERHEAD;
                if (size < frameLength) return;
                if (uint16(frameLength - 2) != crc16(pending, frameLength - 2)) {
                    discard(1);
                    continue;
                }
                Frame frame = new Frame(pending[3] & 0xff, uint16(4),
                        Arrays.copyOfRange(pending, 8, frameLength - 2));
                discard(frameLength);
                callback.accept(frame);
            }
        }

        private int uint16(int offset) {
            return (pending[offset] & 0xff) | ((pending[offset + 1] & 0xff) << 8);
        }

        private void discard(int count) {
            size -= count;
            System.arraycopy(pending, count, pending, 0, size);
        }
    }

    static Info info(byte[] data) throws IOException {
        try {
            ByteBuffer in = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            int schema = in.get() & 0xff;
            if (schema != 1) throw new IOException("设备状态协议版本不受支持");
            int mode = in.get() & 0xff;
            int rotation = in.get() & 0xff;
            int slot = in.get() & 0xff;
            int flags = in.get() & 0xff;
            in.getShort(); // TX power fields
            long interval = Integer.toUnsignedLong(in.getInt());
            int lat = in.getInt();
            int lon = in.getInt();
            int temp = in.getShort();
            in.getLong(); // weather cache timestamp
            String timezone = getString(in);
            String plan = getString(in);
            boolean active = in.get() != 0;
            int uploadSlot = in.get() & 0xff;
            int uploadId = in.getInt();
            int total = in.getInt();
            int offset = in.getInt();
            int settings = in.hasRemaining() ? in.get() & 0xff : -1;
            if (mode > 3 || rotation > 3 || slot > 3 || in.hasRemaining() ||
                    (settings >= 0 && ((settings & 0xc0) != 0 || (settings & 0x30) == 0x20 ||
                    ((settings & 8) != 0 && (settings & 6) != 6))) ||
                    (active && (uploadSlot > 3 || !PhotoCodec.validLength(total)
                    || offset < 0 || offset > total))) {
                throw new IOException("设备返回了无效的配置");
            }
            return new Info(mode, rotation, slot, flags, settings, interval, lat, lon, temp,
                    timezone, plan, active, uploadSlot, uploadId, offset);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IOException("设备返回的状态不完整", e);
        }
    }

    private static String getString(ByteBuffer data) {
        byte[] text = new byte[data.get() & 0xff];
        data.get(text);
        return new String(text, StandardCharsets.UTF_8);
    }

    static byte[] wifiCredentials(String ssid, String password) {
        return wifiCredentials(ssid.getBytes(StandardCharsets.UTF_8), password);
    }

    static byte[] wifiCredentials(byte[] name, String password) {
        byte[] secret = password.getBytes(StandardCharsets.UTF_8);
        if (name.length < 1 || name.length > 32 || secret.length > 64) {
            throw new IllegalArgumentException("SSID 需为 1–32 字节，密码最多 64 字节");
        }
        if (hasControlBytes(name) || hasControlBytes(secret)) {
            throw new IllegalArgumentException("SSID 或密码含有控制字符");
        }
        return bytes(2 + name.length + secret.length).put((byte) name.length)
                .put((byte) secret.length).put(name).put(secret).array();
    }

    private static boolean hasControlBytes(byte[] field) {
        for (byte value : field) {
            if ((value & 0xff) < 32 || value == 127) return true;
        }
        return false;
    }

    static int wifiScanId(byte[] data) throws IOException {
        int id = read(data, 2).getShort() & 0xffff;
        if (id == 0) throw new IOException("设备返回了无效的 Wi-Fi 扫描编号");
        return id;
    }

    static byte[] wifiScanRequest(int id, int offset) {
        return bytes(3).putShort((short) id).put((byte) offset).array();
    }

    static WifiScanPage wifiScanPage(byte[] data, int requestedOffset) throws IOException {
        try {
            ByteBuffer in = ByteBuffer.wrap(data);
            int state = in.get() & 0xff;
            int total = in.get() & 0xff;
            int offset = in.get() & 0xff;
            int count = in.get() & 0xff;
            if (state > SCAN_FAILED || total > 20 || offset != requestedOffset || offset > total
                    || count != Math.min(5, total - offset) || (state != SCAN_READY && total != 0)) {
                throw new IOException("设备返回了无效的 Wi-Fi 扫描页");
            }
            List<WifiNetwork> networks = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int length = in.get() & 0xff;
                int rssi = in.get();
                int security = in.get() & 0xff;
                if (length < 1 || length > 32 || security > NETWORK_UNSUPPORTED) {
                    throw new IOException("设备返回了无效的 Wi-Fi 条目");
                }
                byte[] ssid = new byte[length];
                in.get(ssid);
                if (hasControlBytes(ssid)) throw new IOException("Wi-Fi 名称含有控制字符");
                networks.add(new WifiNetwork(ssid, rssi, security));
            }
            if (in.hasRemaining()) throw new IOException("Wi-Fi 扫描页含有多余数据");
            return new WifiScanPage(state, total, networks);
        } catch (java.nio.BufferUnderflowException error) {
            throw new IOException("设备返回的 Wi-Fi 扫描页不完整", error);
        }
    }

    static byte[] timezone(String text) {
        if (text.length() > 63 || !text.matches("[A-Za-z0-9_+.,:-]+(/[A-Za-z0-9_+.,:-]+)*")) {
            throw new IllegalArgumentException("请输入有效时区，例如 Asia/Shanghai");
        }
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] displayExperiments(boolean colorGray, boolean fastClock,
                                     boolean clockEnabled, boolean seconds) {
        if (seconds && (!clockEnabled || !fastClock)) {
            throw new IllegalArgumentException("显示秒需要开启时钟和局部黑白快刷");
        }
        return new byte[]{(byte)(colorGray ? 1 : 0), (byte)(fastClock ? 1 : 0),
                (byte)(clockEnabled ? 1 : 0), (byte)(seconds ? 1 : 0)};
    }

    static byte[] qweatherCredentials(String hostInput, String keyInput) {
        String host = hostInput.trim().toLowerCase(Locale.ROOT);
        String key = keyInput.trim();
        if (host.isEmpty() && key.isEmpty()) return EMPTY;
        if (host.startsWith("https://")) host = host.substring(8);
        if (host.endsWith("/")) host = host.substring(0, host.length() - 1);
        if (host.length() > 96 || !host.matches(
                "([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+qweatherapi\\.com")) {
            throw new IllegalArgumentException("请输入和风天气控制台分配的 API Host");
        }
        if (!key.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("请输入和风天气 API Key（最多 64 个字母、数字、连字符或下划线）");
        }
        byte[] domain = host.getBytes(StandardCharsets.US_ASCII);
        byte[] secret = key.getBytes(StandardCharsets.US_ASCII);
        return bytes(1 + domain.length + secret.length).put((byte) domain.length).put(domain).put(secret).array();
    }

    static byte[] location(double lat, double lon) {
        if (!Double.isFinite(lat) || !Double.isFinite(lon)
                || Math.abs(lat) > 90 || Math.abs(lon) > 180) {
            throw new IllegalArgumentException("纬度须在 ±90° 内，经度须在 ±180° 内");
        }
        return bytes(8).putInt((int) Math.round(lat * 1e7))
                .putInt((int) Math.round(lon * 1e7)).array();
    }

    static byte[] todayPlan(String text) {
        byte[] plan = text.getBytes(StandardCharsets.UTF_8);
        if (plan.length > 30 || text.codePoints().anyMatch(value -> value < 32 || value == 127)) {
            throw new IllegalArgumentException("今日计划最多 30 个 UTF-8 字节且仅支持单行");
        }
        return plan;
    }
}
