package top.minesunshineone.hyperprotect.database.postgres;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import net.coreprotect.utility.serialize.BinaryCodecSupport;

/**
 * PostgreSQL wire-protocol {@code COPY ... FROM STDIN (FORMAT BINARY)} encoder.
 *
 * <p>Implements the official PostgreSQL binary copy specification:
 * <ol>
 *   <li>11-byte header signature {@code "PGCOPY\n\377\r\n\0"}</li>
 *   <li>4-byte flags field ({@code 0}) and 4-byte header extension length ({@code 0})</li>
 *   <li>Per tuple: 2-byte big-endian column count, followed by big-endian length-prefixed values ({@code -1} = NULL)</li>
 *   <li>2-byte trailer ({@code -1} / {@code 0xFFFF})</li>
 * </ol>
 */
public final class PostgresBinaryCopyEncoder {

    public static final byte[] HEADER_SIGNATURE = new byte[] {
            'P', 'G', 'C', 'O', 'P', 'Y', '\n', (byte) 0xFF, '\r', '\n', 0
    };

    private final ByteArrayOutputStream out;
    private boolean finished;

    public PostgresBinaryCopyEncoder(int initialCapacity) {
        this.out = new ByteArrayOutputStream(Math.max(256, initialCapacity));
        writeHeader();
    }

    private void writeHeader() {
        out.write(HEADER_SIGNATURE, 0, HEADER_SIGNATURE.length);
        writeRawInt(0); // flags field
        writeRawInt(0); // header extension area length
    }

    public void startRow(int columnCount) {
        ensureNotFinished();
        writeRawShort((short) columnCount);
    }

    public void writeNull() {
        ensureNotFinished();
        writeRawInt(-1);
    }

    public void writeSmallInt(short value) {
        ensureNotFinished();
        writeRawInt(2);
        writeRawShort(value);
    }

    public void writeSmallInt(int value) {
        writeSmallInt((short) value);
    }

    public void writeInt(int value) {
        ensureNotFinished();
        writeRawInt(4);
        writeRawInt(value);
    }

    public void writeLong(long value) {
        ensureNotFinished();
        writeRawInt(8);
        writeRawLong(value);
    }

    public void writeNullableLong(Long value) {
        if (value == null) {
            writeNull();
        }
        else {
            writeLong(value);
        }
    }

    public void writeBytea(byte[] value) {
        ensureNotFinished();
        if (value == null) {
            writeRawInt(-1);
            return;
        }
        writeRawInt(value.length);
        out.write(value, 0, value.length);
    }

    public void writeText(String value) {
        ensureNotFinished();
        if (value == null) {
            writeRawInt(-1);
            return;
        }
        String sanitized = BinaryCodecSupport.sanitizePostgresText(value);
        byte[] utf8 = sanitized.getBytes(StandardCharsets.UTF_8);
        writeRawInt(utf8.length);
        out.write(utf8, 0, utf8.length);
    }

    public void writeUuid(UUID value) {
        ensureNotFinished();
        if (value == null) {
            writeRawInt(-1);
            return;
        }
        writeRawInt(16);
        writeRawLong(value.getMostSignificantBits());
        writeRawLong(value.getLeastSignificantBits());
    }

    public byte[] finish() {
        if (!finished) {
            writeRawShort((short) -1);
            finished = true;
        }
        return out.toByteArray();
    }

    private void ensureNotFinished() {
        if (finished) {
            throw new IllegalStateException("PostgreSQL binary COPY encoder is already finished");
        }
    }

    private void writeRawShort(short value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private void writeRawInt(int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private void writeRawLong(long value) {
        out.write((int) ((value >>> 56) & 0xFF));
        out.write((int) ((value >>> 48) & 0xFF));
        out.write((int) ((value >>> 40) & 0xFF));
        out.write((int) ((value >>> 32) & 0xFF));
        out.write((int) ((value >>> 24) & 0xFF));
        out.write((int) ((value >>> 16) & 0xFF));
        out.write((int) ((value >>> 8) & 0xFF));
        out.write((int) (value & 0xFF));
    }
}
