package com.epd.calendar;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@SuppressLint("MissingPermission")
final class BleLink implements PhotoTransfer.Transport {
    static final UUID SERVICE = uuid("0001");
    private static final UUID CONTROL = uuid("0002");
    private static final UUID NOTIFY = uuid("0003");
    private static final UUID IMAGE = uuid("0004");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    interface Listener { void disconnected(String address); }

    private enum Kind { CONNECTED, LOST, MTU, SERVICES, SUBSCRIBED, WRITTEN, NOTIFY }
    private record Event(Kind kind, int status, int value, byte[] data) {}

    private final Context context;
    private final Listener listener;
    private volatile Session active;
    private volatile boolean disposed;
    // The firmware can retain its last few sequences across a BLE reconnection.
    private int nextSequence = ThreadLocalRandom.current().nextInt(0x10000);

    BleLink(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    private static UUID uuid(String suffix) {
        return UUID.fromString("7b4d" + suffix + "-6a6c-4c61-9f20-65706463616c");
    }

    private final class Session extends BluetoothGattCallback {
        final String address;
        final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
        final Protocol.Decoder decoder = new Protocol.Decoder();
        volatile boolean ready;
        volatile boolean closed;
        volatile BluetoothGatt gatt;
        BluetoothGattCharacteristic control;
        BluetoothGattCharacteristic image;
        int mtu = 23;
        int sequence = -1;
        int responseType;
        byte[] response;

        Session(String address) { this.address = address; }

        private void event(Kind kind, int status, int value, byte[] data) {
            if (!closed) events.offer(new Event(kind, status, value, data));
        }

        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                event(Kind.CONNECTED, status, 0, null);
            } else if (state == BluetoothProfile.STATE_DISCONNECTED
                    || status != BluetoothGatt.GATT_SUCCESS) {
                boolean wasReady = ready;
                ready = false;
                event(Kind.LOST, status, 0, null);
                if (wasReady && !closed) listener.disconnected(address);
            }
        }

        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            event(Kind.MTU, status, mtu, null);
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            event(Kind.SERVICES, status, 0, null);
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor,
                                                int status) {
            if (CCCD.equals(descriptor.getUuid()) && NOTIFY.equals(descriptor.getCharacteristic().getUuid())) {
                event(Kind.SUBSCRIBED, status, 0, null);
            }
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g,
                BluetoothGattCharacteristic characteristic, int status) {
            UUID id = characteristic.getUuid();
            if (CONTROL.equals(id) || IMAGE.equals(id)) event(Kind.WRITTEN, status, 0, null);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic characteristic, byte[] value) {
            if (NOTIFY.equals(characteristic.getUuid())) {
                event(Kind.NOTIFY, 0, 0, value.clone());
            }
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g,
                BluetoothGattCharacteristic characteristic) {
            if (Build.VERSION.SDK_INT < 33 && characteristic.getValue() != null) {
                onCharacteristicChanged(g, characteristic, characteristic.getValue());
            }
        }

        void notification(byte[] value) {
            decoder.accept(value, frame -> {
                if (frame.sequence() == sequence && frame.type() == responseType) {
                    response = frame.payload();
                }
            });
        }
    }

    // Connect, exchange and disconnect run on the Activity's single device worker.
    void connect(BluetoothDevice device) throws IOException, InterruptedException {
        disconnect();
        Session s = new Session(device.getAddress());
        synchronized (this) {
            if (disposed) throw new IOException("蓝牙已关闭");
            active = s;
        }
        try {
            BluetoothGatt g = device.connectGatt(context, false, s, BluetoothDevice.TRANSPORT_LE);
            synchronized (this) {
                if (s.closed) {
                    if (g != null) g.close();
                    throw new IOException("连接已取消");
                }
                s.gatt = g;
            }
            if (g == null) throw new IOException("无法建立蓝牙连接");
            required(s, Kind.CONNECTED, 15_000, "蓝牙连接超时");
            if (g.requestMtu(517)) {
                Event negotiated = await(s, Kind.MTU, 5_000);
                if (negotiated != null && negotiated.status == BluetoothGatt.GATT_SUCCESS) {
                    s.mtu = Math.max(23, negotiated.value);
                }
            }
            if (!g.discoverServices()) throw new IOException("无法发现设备服务");
            required(s, Kind.SERVICES, 10_000, "发现设备服务超时");
            BluetoothGattService service = g.getService(SERVICE);
            if (service == null) throw new IOException("设备缺少墨屏 BLE v1 服务");
            s.control = service.getCharacteristic(CONTROL);
            s.image = service.getCharacteristic(IMAGE);
            BluetoothGattCharacteristic notify = service.getCharacteristic(NOTIFY);
            BluetoothGattDescriptor cccd = notify == null ? null : notify.getDescriptor(CCCD);
            if (s.control == null || s.image == null || cccd == null) {
                throw new IOException("设备缺少 BLE v1 特征");
            }
            if (!g.setCharacteristicNotification(notify, true) || !subscribe(g, cccd)) {
                throw new IOException("无法订阅设备响应");
            }
            required(s, Kind.SUBSCRIBED, 7_000, "订阅设备响应超时");
            s.ready = true;
        } catch (IOException | InterruptedException | RuntimeException error) {
            closeSession(s);
            throw error;
        }
    }

    boolean isReady() {
        Session s = active;
        return s != null && s.ready;
    }

    String address() {
        Session s = active;
        return s == null ? null : s.address;
    }

    @Override public int attributeSize() throws IOException {
        return Math.min(512, connected().mtu - 3);
    }

    void fastTransfer(boolean enabled) {
        Session s = active;
        if (s != null && s.ready) {
            s.gatt.requestConnectionPriority(enabled ? BluetoothGatt.CONNECTION_PRIORITY_HIGH
                    : BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
        }
    }

    @Override public byte[] exchange(int type, byte[] payload) throws IOException, InterruptedException {
        return exchange(type, payload, false);
    }

    byte[] exchangeOnce(int type, byte[] payload) throws IOException, InterruptedException {
        return exchange(type, payload, true);
    }

    private byte[] exchange(int type, byte[] payload, boolean poll)
            throws IOException, InterruptedException {
        Session s = connected();
        int busyLimit = poll ? 1 : 4;
        for (int busyAttempt = 0; busyAttempt < busyLimit; busyAttempt++) {
            int sequence = nextSequence++ & 0xffff;
            byte[] frame = Protocol.encode(type, sequence, payload);
            int waitMs = poll ? 2_000
                    : (type == Protocol.PHOTO_BEGIN || type == Protocol.PHOTO_END ? 20_000 : 6_000);
            s.sequence = sequence;
            s.responseType = type | 0x80;
            s.decoder.reset();
            try {
                int attemptLimit = poll ? 1 : 3;
                for (int attempt = 0; attempt < attemptLimit && s.response == null; attempt++) {
                    if (attempt != 0) s.decoder.reset();
                    writeFrame(s, type == Protocol.PHOTO_DATA ? s.image : s.control, frame);
                    if (s.response == null) await(s, Kind.NOTIFY, waitMs);
                }
                if (s.response == null) throw new IOException("未收到设备确认，可重新读取设备状态");
                if (s.response.length == 0) throw new IOException("设备响应缺少状态码");
                int status = s.response[0] & 0xff;
                if (status == 0) return Arrays.copyOfRange(s.response, 1, s.response.length);
                if (status != Protocol.BUSY || busyAttempt + 1 == busyLimit) {
                    throw new Protocol.DeviceError(status);
                }
            } finally {
                s.sequence = -1;
                s.response = null;
            }
            Thread.sleep(160L << busyAttempt);
        }
        throw new AssertionError();
    }

    private Session connected() throws IOException {
        Session s = active;
        if (s == null || !s.ready) throw new IOException("请先连接墨屏设备");
        return s;
    }

    private void writeFrame(Session s, BluetoothGattCharacteristic target, byte[] frame)
            throws IOException, InterruptedException {
        int chunk = Math.min(512, s.mtu - 3);
        try {
            for (int offset = 0; offset < frame.length; offset += chunk) {
                byte[] value = Arrays.copyOfRange(frame, offset, Math.min(frame.length, offset + chunk));
                if (!write(s.gatt, target, value)) throw new IOException("无法写入蓝牙设备");
                required(s, Kind.WRITTEN, 7_000, "蓝牙写入超时，请重新连接");
            }
        } catch (IOException | InterruptedException | RuntimeException error) {
            // An incomplete frame may still be buffered by the device until reconnect.
            closeSession(s);
            throw error;
        }
    }

    private void required(Session s, Kind kind, int timeout, String timeoutMessage)
            throws IOException, InterruptedException {
        Event event = await(s, kind, timeout);
        if (event == null) throw new IOException(timeoutMessage);
        if (event.status != BluetoothGatt.GATT_SUCCESS) {
            throw new IOException("蓝牙操作失败（" + event.status + "）");
        }
    }

    private Event await(Session s, Kind expected, int timeout)
            throws IOException, InterruptedException {
        long until = SystemClock.elapsedRealtime() + timeout;
        for (long left = timeout; left > 0; left = until - SystemClock.elapsedRealtime()) {
            Event event = s.events.poll(left, TimeUnit.MILLISECONDS);
            if (event == null) return null;
            if (event.kind == Kind.LOST || s.closed) {
                closeSession(s);
                throw new IOException("蓝牙已断开（" + event.status + "）");
            }
            if (event.kind == Kind.NOTIFY) {
                s.notification(event.data);
                if (expected == Kind.NOTIFY && s.response != null) return event;
            } else if (event.kind == expected) {
                return event;
            }
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static boolean write(BluetoothGatt g, BluetoothGattCharacteristic characteristic,
                                 byte[] value) {
        int type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if (Build.VERSION.SDK_INT >= 33) {
            return g.writeCharacteristic(characteristic, value, type) == BluetoothStatusCodes.SUCCESS;
        }
        characteristic.setWriteType(type);
        return characteristic.setValue(value) && g.writeCharacteristic(characteristic);
    }

    @SuppressWarnings("deprecation")
    private static boolean subscribe(BluetoothGatt g, BluetoothGattDescriptor cccd) {
        byte[] value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        if (Build.VERSION.SDK_INT >= 33) {
            return g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS;
        }
        return cccd.setValue(value) && g.writeDescriptor(cccd);
    }

    void disconnect() {
        Session s = active;
        if (s != null) closeSession(s);
    }

    synchronized void dispose() {
        disposed = true;
        disconnect();
    }

    private synchronized void closeSession(Session s) {
        if (s.closed) return;
        s.closed = true;
        s.ready = false;
        if (active == s) active = null;
        s.events.clear();
        s.events.offer(new Event(Kind.LOST, 0, 0, null));
        if (s.gatt != null) {
            try {
                s.gatt.disconnect();
            } catch (SecurityException ignored) {
                // Nearby Devices permission can be revoked while the app is still open.
            } finally {
                try {
                    s.gatt.close();
                } catch (SecurityException ignored) {}
            }
        }
    }
}
