package com.epd.calendar;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

final class PhotoTransfer {
    record Job(String address, int slot, int id, int rotation, byte[] image) {
        Job {
            if (slot < 0 || slot > 3 || rotation < 0 || rotation > 3
                    || !PhotoCodec.validLength(image.length)) {
                throw new IllegalArgumentException("上传任务格式异常");
            }
        }

        static Job create(String address, int slot, PhotoCodec.Result preview) {
            return new Job(address, slot, ThreadLocalRandom.current().nextInt(),
                    preview.rotation(), preview.packed());
        }

        boolean owns(Protocol.Info info) {
            return info.uploadActive() && info.uploadId() == id && info.uploadSlot() == slot;
        }
    }

    interface Transport {
        int attributeSize() throws IOException;
        byte[] exchange(int type, byte[] payload) throws IOException, InterruptedException;
    }

    interface Progress { void update(int offset, boolean committing); }

    static boolean upload(Transport link, Job job, BooleanSupplier cancel, Progress progress)
            throws IOException, InterruptedException {
        byte[] image = job.image();
        int crc = PhotoCodec.crc32(image);
        int dataSize = Math.min(Protocol.MAX_PAYLOAD - 4,
                link.attributeSize() - Protocol.FRAME_OVERHEAD - 4);
        if (dataSize < 1) throw new IOException("蓝牙 MTU 无法传输图像");

        byte[] begin = Protocol.bytes(13).putInt(job.id()).put((byte) job.slot())
                .putInt(image.length).putInt(crc).array();
        byte[] reply;
        try {
            reply = link.exchange(Protocol.PHOTO_BEGIN, begin);
        } catch (Protocol.DeviceError error) {
            if (image.length == R39Photo.BYTES &&
                    (error.status == Protocol.NOT_SUPPORTED || error.status == Protocol.INVALID)) {
                throw new IOException("设备需要新版固件和分区表才能接收 1×1 彩色灰阶照片", error);
            }
            throw error;
        }
        ByteBuffer start = Protocol.read(reply, 9);
        int slot = start.get() & 0xff;
        int offset = start.getInt();
        if (slot != job.slot() || start.getInt() != image.length || offset < 0 || offset > image.length) {
            throw new IOException("设备返回了无效的上传进度");
        }
        progress.update(offset, false);
        while (!cancel.getAsBoolean() && offset < image.length) {
            int count = Math.min(dataSize, image.length - offset);
            byte[] data = Protocol.bytes(count + 4).putInt(offset).put(image, offset, count).array();
            int next = Protocol.read(link.exchange(Protocol.PHOTO_DATA, data), 4).getInt();
            if (next < offset + count || next > image.length) {
                throw new IOException("设备确认的图像偏移异常");
            }
            offset = next;
            progress.update(offset, false);
        }

        if (cancel.getAsBoolean()) {
            Protocol.read(link.exchange(Protocol.PHOTO_ABORT, Protocol.EMPTY), 0);
            return false;
        }
        progress.update(image.length, true);
        ByteBuffer end = Protocol.read(link.exchange(Protocol.PHOTO_END,
                Protocol.bytes(4).putInt(crc).array()), 9);
        if ((end.get() & 0xff) != job.slot() || end.getInt() != job.id()
                || end.getInt() != image.length) {
            throw new IOException("设备提交的图像信息异常");
        }
        return true;
    }
}
