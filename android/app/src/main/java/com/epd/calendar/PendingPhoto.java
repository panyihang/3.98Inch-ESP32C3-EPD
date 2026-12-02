package com.epd.calendar;

import android.content.Context;
import android.util.AtomicFile;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

final class PendingPhoto {
    private static final int LEGACY_FORMAT = 0x45504431;
    private static final int FORMAT = 0x45504432;
    private final AtomicFile file;

    PendingPhoto(Context context) {
        file = new AtomicFile(new File(context.getFilesDir(), "pending-photo.bin"));
    }

    PhotoTransfer.Job read() throws IOException {
        try (DataInputStream in = new DataInputStream(file.openRead())) {
            int format = in.readInt();
            if (format != FORMAT && format != LEGACY_FORMAT) throw new IOException("暂存照片的格式无效");
            String address = in.readUTF();
            int slot = in.readUnsignedByte();
            int id = in.readInt();
            int rotation = in.readUnsignedByte();
            int crc = in.readInt();
            int length = format == FORMAT ? in.readInt() : PhotoCodec.BYTE_COUNT;
            if (!PhotoCodec.validLength(length)) throw new IOException("暂存照片长度无效");
            byte[] data = new byte[length];
            in.readFully(data);
            if (PhotoCodec.crc32(data) != crc || in.read() != -1) {
                throw new IOException("暂存照片校验失败");
            }
            return new PhotoTransfer.Job(address, slot, id, rotation, data);
        } catch (FileNotFoundException ignored) {
            return null;
        } catch (IllegalArgumentException e) {
            throw new IOException("暂存照片的格式无效", e);
        }
    }

    void save(PhotoTransfer.Job job) throws IOException {
        FileOutputStream stream = file.startWrite();
        try {
            DataOutputStream out = new DataOutputStream(stream);
            out.writeInt(FORMAT);
            out.writeUTF(job.address());
            out.writeByte(job.slot());
            out.writeInt(job.id());
            out.writeByte(job.rotation());
            out.writeInt(PhotoCodec.crc32(job.image()));
            out.writeInt(job.image().length);
            out.write(job.image());
            out.flush();
            file.finishWrite(stream);
        } catch (IOException error) {
            file.failWrite(stream);
            throw error;
        }
    }

    void clear() { file.delete(); }
}
