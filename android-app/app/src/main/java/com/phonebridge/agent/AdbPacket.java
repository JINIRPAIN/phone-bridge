package com.phonebridge.agent;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * ADB wire packet codec (AOSP adb.h): 24-byte little-endian header
 * {command, arg0, arg1, data_length, data_check, magic} followed by payload.
 * magic = command ^ 0xffffffff, data_check = sum of payload bytes.
 */
public final class AdbPacket {

    public static final int A_CNXN = 0x4e584e43;
    public static final int A_OPEN = 0x4e45504f;
    public static final int A_OKAY = 0x59414b4f;
    public static final int A_CLSE = 0x45534c43;
    public static final int A_WRTE = 0x45545257;
    public static final int A_AUTH = 0x48545541;
    public static final int A_STLS = 0x534c5453;

    public static final int A_VERSION = 0x01000001;        // skip-checksum version
    public static final int A_STLS_VERSION = 0x01000000;
    public static final int MAX_PAYLOAD = 1024 * 1024;

    public final int command;
    public final int arg0;
    public final int arg1;
    public final byte[] data;

    public AdbPacket(int command, int arg0, int arg1, byte[] data) {
        this.command = command;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.data = data == null ? new byte[0] : data;
    }

    public byte[] encode() {
        byte[] out = new byte[24 + data.length];
        putLe32(out, 0, command);
        putLe32(out, 4, arg0);
        putLe32(out, 8, arg1);
        putLe32(out, 12, data.length);
        putLe32(out, 16, checksum(data));
        putLe32(out, 20, command ^ 0xffffffff);
        System.arraycopy(data, 0, out, 24, data.length);
        return out;
    }

    public void writeTo(OutputStream out) throws IOException {
        out.write(encode());
        out.flush();
    }

    public static AdbPacket readFrom(InputStream in) throws IOException {
        byte[] header = readFully(in, 24);
        int command = getLe32(header, 0);
        int arg0 = getLe32(header, 4);
        int arg1 = getLe32(header, 8);
        int length = getLe32(header, 12);
        int check = getLe32(header, 16);
        int magic = getLe32(header, 20);
        if (magic != (command ^ 0xffffffff)) {
            throw new IOException("ADB packet magic mismatch for command "
                    + commandName(command));
        }
        if (length < 0 || length > MAX_PAYLOAD) {
            throw new IOException("ADB packet payload too large: " + length);
        }
        byte[] data = length == 0 ? new byte[0] : readFully(in, length);
        // With A_VERSION_SKIP_CHECKSUM the peer may send check=0; only verify
        // when a checksum is present.
        if (check != 0 && check != checksum(data)) {
            throw new IOException("ADB packet checksum mismatch");
        }
        return new AdbPacket(command, arg0, arg1, data);
    }

    public static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(buf, offset, length - offset);
            if (read < 0) throw new EOFException("stream closed after " + offset + "/" + length);
            offset += read;
        }
        return buf;
    }

    public static int checksum(byte[] data) {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        return sum;
    }

    public static String commandName(int command) {
        switch (command) {
            case A_CNXN: return "CNXN";
            case A_OPEN: return "OPEN";
            case A_OKAY: return "OKAY";
            case A_CLSE: return "CLSE";
            case A_WRTE: return "WRTE";
            case A_AUTH: return "AUTH";
            case A_STLS: return "STLS";
            default: return "0x" + Integer.toHexString(command);
        }
    }

    static void putLe32(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xff);
        out[offset + 1] = (byte) ((value >>> 8) & 0xff);
        out[offset + 2] = (byte) ((value >>> 16) & 0xff);
        out[offset + 3] = (byte) ((value >>> 24) & 0xff);
    }

    static int getLe32(byte[] in, int offset) {
        return (in[offset] & 0xff)
                | ((in[offset + 1] & 0xff) << 8)
                | ((in[offset + 2] & 0xff) << 16)
                | ((in[offset + 3] & 0xff) << 24);
    }
}
