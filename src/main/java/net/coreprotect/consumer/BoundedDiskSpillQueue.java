package net.coreprotect.consumer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.jctools.queues.MpscChunkedArrayQueue;

import net.coreprotect.utility.ErrorReporter;

/**
 * Bounded ingestion queue. Normal records retain FIFO order across memory, disk and
 * live-object overflow; only explicit priority retries may bypass older events.
 * Under hard exhaustion machine events are shed and critical publications fail explicitly.
 */
public final class BoundedDiskSpillQueue {

    public static final double DEFAULT_QUEUE_MEMORY_PERCENT = 0.0015; // 0.15% of max heap (160G -> 240 MB)
    public static final int DEFAULT_MIN_MEMORY_MB = 32;
    public static final int DEFAULT_MAX_MEMORY_MB = 512;
    private static final int ESTIMATED_BYTES_PER_RECORD = 512;
    private static final int MIN_CAPACITY = 4096;
    private static final int MAX_CAPACITY = 1 << 20; // 1,048,576
    private static final long MAX_SEGMENT_BYTES = 8L * 1024L * 1024L; // 8 MB per spill segment
    private static final int SPILL_MAGIC = 0x48505351; // "HPSQ"
    private static final byte SPILL_VERSION = 1;

    // Value type tags for compact binary spill codec
    private static final byte TAG_NULL = 0;
    private static final byte TAG_STRING = 1;
    private static final byte TAG_INT = 2;
    private static final byte TAG_LONG = 3;
    private static final byte TAG_BOOL = 4;
    private static final byte TAG_MATERIAL = 5;
    private static final byte TAG_LOCATION = 6;
    private static final byte TAG_PAYLOAD = 8;
    private static final byte TAG_OBJECT_ARRAY = 9;
    private static final byte TAG_UUID = 10;

    public enum OfferOutcome {
        ENQUEUED_MEMORY,
        ENQUEUED_PRIORITY,
        SPILLED_DISK,
        DROPPED_MACHINE_OVERLOAD
    }

    // Unsupported live payloads must retain their concrete type until the consumer handles them.
    private record LiveEntry(long diskFence, ConsumerRecord record) {}
    private long diskOffers;
    private final Deque<LiveEntry> overflow = new ArrayDeque<>();
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int MAX_ELEMENTS = 4096;

    private final MpscChunkedArrayQueue<ConsumerRecord> mpscQueue;
    private final ConcurrentLinkedDeque<ConsumerRecord> priorityQueue = new ConcurrentLinkedDeque<>();
    private final int maxInMemoryCapacity;

    private final Path spillDirectory;
    private volatile long maxSpillBytes;
    private final Object spillLock = new Object();
    private final Deque<SpillSegment> segments = new ArrayDeque<>();
    private SpillSegment activeWriteSegment;
    private SpillReader activeReader;
    private long currentSpillBytes = 0L;

    private final AtomicLong spilledCount = new AtomicLong();
    private final AtomicLong recoveredCount = new AtomicLong();
    private final AtomicLong droppedMachineCount = new AtomicLong();
    private final AtomicLong priorityCount = new AtomicLong();

    public BoundedDiskSpillQueue(Path spillDirectory) {
        this(computeHeapScaledCapacity(Runtime.getRuntime().maxMemory(), DEFAULT_QUEUE_MEMORY_PERCENT, DEFAULT_MIN_MEMORY_MB, DEFAULT_MAX_MEMORY_MB),
                spillDirectory,
                computeHeapScaledMemoryBytes(Runtime.getRuntime().maxMemory(), DEFAULT_QUEUE_MEMORY_PERCENT, DEFAULT_MIN_MEMORY_MB, DEFAULT_MAX_MEMORY_MB) * 4L);
    }

    public BoundedDiskSpillQueue(int maxInMemoryCapacity, Path spillDirectory, long maxSpillBytes) {
        int clampedMax = clampPow2(maxInMemoryCapacity, 16, MAX_CAPACITY);
        int initialChunk = Math.min(clampedMax / 2, Math.max(8, clampedMax / 16));
        initialChunk = clampPow2(initialChunk, 8, Math.max(8, clampedMax / 2));
        this.maxInMemoryCapacity = clampedMax;
        this.mpscQueue = new MpscChunkedArrayQueue<>(initialChunk, clampedMax);
        this.spillDirectory = spillDirectory;
        this.maxSpillBytes = Math.max(0L, maxSpillBytes);
    }

    public static long computeHeapScaledMemoryBytes(long maxHeapBytes, double percent, int minMb, int maxMb) {
        long minBytes = Math.max(1L, minMb) * 1024L * 1024L;
        long maxBytes = Math.max(minBytes, Math.max(1L, maxMb) * 1024L * 1024L);
        long computed = Math.round(Math.max(0L, maxHeapBytes) * Math.max(0.0, percent));
        return Math.max(minBytes, Math.min(maxBytes, computed));
    }

    public static int computeCapacityFromBytes(long memBytes) {
        long safeBytes = Math.max(1L, memBytes);
        long records = safeBytes / ESTIMATED_BYTES_PER_RECORD;
        return clampPow2((int) Math.min(MAX_CAPACITY, Math.max(MIN_CAPACITY, records)), MIN_CAPACITY, MAX_CAPACITY);
    }

    public static int computeHeapScaledCapacity(long maxHeapBytes, double percent, int minMb, int maxMb) {
        long memBytes = computeHeapScaledMemoryBytes(maxHeapBytes, percent, minMb, maxMb);
        return computeCapacityFromBytes(memBytes);
    }

    boolean hasSpillDirectory() { return spillDirectory != null; }

    public long maxSpillBytes() {
        return maxSpillBytes;
    }

    public void setMaxSpillBytes(long maxSpillBytes) {
        this.maxSpillBytes = Math.max(0L, maxSpillBytes);
    }

    /**
     * Chooses the admission tier atomically with respect to draining.
     *
     * @param record         the consumer record
     * @param priorityFirst  whether this record must bypass normal FIFO order (e.g. rollback retry)
     * @param critical       true for rollback publications or player events that must never be dropped
     */
    public synchronized OfferOutcome offer(ConsumerRecord record, boolean priorityFirst, boolean critical) {
        Objects.requireNonNull(record, "record");
        if (priorityFirst) {
            checkOverflowBudget();
            priorityQueue.addFirst(record);
            priorityCount.incrementAndGet();
            return OfferOutcome.ENQUEUED_PRIORITY;
        }

        // Only use a faster tier when no older records would be overtaken.
        if (overflow.isEmpty() && spilledCount.get() == 0 && mpscQueue.offer(record)) {
            return OfferOutcome.ENQUEUED_MEMORY;
        }

        // In-memory MPSC queue is full -> attempt disk spill
        if (spillDirectory != null && maxSpillBytes > 0L && trySpillToDisk(record)) {
            return OfferOutcome.SPILLED_DISK;
        }

        // Disk spill unavailable or full: shed '#' machine events first, NEVER drop player/rollback events!
        if (!critical && record.isMachineEvent()) {
            droppedMachineCount.incrementAndGet();
            return OfferOutcome.DROPPED_MACHINE_OVERLOAD;
        }

        // Live-object and disk-full fallback remains behind all admitted normal records.
        checkOverflowBudget();
        overflow.addLast(new LiveEntry(diskOffers, record));
        priorityCount.incrementAndGet();
        return OfferOutcome.ENQUEUED_PRIORITY;
    }

    /**
     * Single-consumer drain method. Drains priority items first, then lock-free MPSC items,
     * and automatically recovers spilled records from disk once memory pressure subsides.
     */
    public int drainTo(Consumer<ConsumerRecord> sink, int maxBatch) {
        Objects.requireNonNull(sink, "sink");
        if (maxBatch <= 0) {
            return 0;
        }

        var chunk = new java.util.ArrayList<ConsumerRecord>(Math.min(maxBatch, 64));
        int total = 0;
        while (total < maxBatch) {
            int count;
            synchronized (this) { count = drainChunk(chunk::add, Math.min(64, maxBatch - total)); }
            for (ConsumerRecord record : chunk) sink.accept(record);
            total += count;
            if (count == 0) break;
            chunk.clear();
        }
        return total;
    }

    private int drainChunk(Consumer<ConsumerRecord> sink, int maxBatch) {
        int drained = 0;

        // 1. Explicit priority retries first
        while (drained < maxBatch) {
            ConsumerRecord rec = priorityQueue.pollFirst();
            if (rec == null) {
                break;
            }
            priorityCount.decrementAndGet();
            sink.accept(rec);
            drained++;
        }

        // 2. Main lock-free MPSC queue
        if (drained < maxBatch) {
            int remaining = maxBatch - drained;
            int fromMpsc = mpscQueue.drain(sink::accept, remaining);
            drained += fromMpsc;
        }

        // Each live entry remembers how many disk records preceded it. A live payload
        // never forces later spillable records to remain in memory.
        while (drained < maxBatch) {
            LiveEntry next = overflow.peekFirst();
            if (spilledCount.get() > 0) {
                drained += drainSpilledFromDisk(sink, maxBatch - drained, next == null ? Long.MAX_VALUE : next.diskFence());
            }
            if (drained == maxBatch || next == null) break;
            overflow.removeFirst();
            priorityCount.decrementAndGet();
            sink.accept(next.record());
            drained++;
        }
        return drained;
    }

    private void checkOverflowBudget() {
        if (priorityCount.get() >= maxInMemoryCapacity) {
            var failure = new IllegalStateException("Audit ingestion overloaded: memory and disk budgets exhausted; record not accepted");
            ErrorReporter.report(failure, false);
            throw failure;
        }
    }

    public int inMemorySize() {
        return mpscQueue.size() + (int) Math.max(0L, priorityCount.get());
    }

    public long spilledSize() {
        return Math.max(0L, spilledCount.get());
    }

    public long totalPendingCount() {
        return inMemorySize() + spilledSize();
    }

    public long droppedMachineCount() {
        return droppedMachineCount.get();
    }

    public long recoveredCount() {
        return recoveredCount.get();
    }

    public int maxInMemoryCapacity() {
        return maxInMemoryCapacity;
    }

    public long currentSpillBytes() {
        synchronized (spillLock) {
            return currentSpillBytes;
        }
    }

    public boolean isEmpty() {
        return priorityCount.get() == 0 && mpscQueue.isEmpty() && spilledCount.get() <= 0L;
    }

    /**
     * Clears all in-memory records and deletes any disk spill segments.
     */
    public synchronized void clear() {
        overflow.clear();
        priorityQueue.clear();
        priorityCount.set(0L);
        mpscQueue.clear();
        synchronized (spillLock) {
            closeReaderLocked();
            closeWriterLocked();
            for (SpillSegment seg : segments) {
                deleteQuietly(seg.path);
            }
            segments.clear();
            currentSpillBytes = 0L;
            spilledCount.set(0L);
            diskOffers = 0;
        }
    }

    private boolean trySpillToDisk(ConsumerRecord record) {
        byte[] encoded = encodeRecord(record);
        if (encoded == null || encoded.length > MAX_FRAME) {
            return false;
        }
        int frameBytes = 4 + encoded.length;
        synchronized (spillLock) {
            if (currentSpillBytes + frameBytes > maxSpillBytes) {
                return false;
            }
            try {
                ensureWriterLocked(frameBytes);
                activeWriteSegment.out.writeInt(encoded.length);
                activeWriteSegment.out.write(encoded);
                activeWriteSegment.bytesWritten += frameBytes;
                activeWriteSegment.recordCount++;
                currentSpillBytes += frameBytes;
                diskOffers++;
                spilledCount.incrementAndGet();
                return true;
            }
            catch (IOException e) {
                ErrorReporter.report(e);
                rotateWriterLocked(); // Never append another frame behind a partial write.
                return false;
            }
        }
    }

    private int drainSpilledFromDisk(Consumer<ConsumerRecord> sink, int limit, long diskFence) {
        int count = 0;
        synchronized (spillLock) {
            if (activeWriteSegment != null && activeWriteSegment.bytesWritten > 0L) {
                // Rotate active write segment if there are no completed segments waiting to be read
                if (activeReader == null && segments.isEmpty()) {
                    rotateWriterLocked();
                }
            }

            while (count < limit) {
                if (activeReader == null) {
                    SpillSegment next = segments.pollFirst();
                    if (next == null) {
                        if (activeWriteSegment != null && activeWriteSegment.recordCount > 0L) {
                            rotateWriterLocked();
                            next = segments.pollFirst();
                        }
                        if (next == null) {
                            break;
                        }
                    }
                    try {
                        activeReader = openReader(next);
                    }
                    catch (IOException e) {
                        ErrorReporter.report(e);
                        currentSpillBytes = Math.max(0L, currentSpillBytes - next.bytesWritten);
                        spilledCount.addAndGet(-next.recordCount);
                        deleteQuietly(next.path);
                        continue;
                    }
                }

                if (activeReader.segment.firstDiskIndex + activeReader.recordsRead >= diskFence) break;
                try {
                    int len;
                    try {
                        len = activeReader.in.readInt();
                    }
                    catch (EOFException eof) {
                        throw new EOFException("Missing audit spill frame");
                    }
                    if (len <= 0 || len > MAX_FRAME) throw new IOException("Invalid audit spill frame size");
                    byte[] payload = activeReader.in.readNBytes(len);
                    if (payload.length < len) throw new EOFException("Truncated audit spill frame");
                    ConsumerRecord decoded = decodeRecord(payload);
                    activeReader.recordsRead++;
                    spilledCount.decrementAndGet();
                    if (activeReader.recordsRead >= activeReader.segment.recordCount) finishActiveReaderLocked();
                    if (decoded == null) throw new IOException("Invalid audit spill payload");
                    recoveredCount.incrementAndGet();
                    sink.accept(decoded);
                    count++;
                }
                catch (IOException e) {
                    ErrorReporter.report(e);
                    finishActiveReaderLocked();
                }
            }
        }
        return count;
    }

    private void ensureWriterLocked(int nextFrameBytes) throws IOException {
        if (activeWriteSegment != null && activeWriteSegment.bytesWritten + nextFrameBytes > MAX_SEGMENT_BYTES) {
            rotateWriterLocked();
        }
        if (activeWriteSegment == null) {
            Files.createDirectories(spillDirectory);
            Path file = Files.createTempFile(spillDirectory, "spill-", ".bin");
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 32768));
            out.writeInt(SPILL_MAGIC);
            out.writeByte(SPILL_VERSION);
            activeWriteSegment = new SpillSegment(file, out, diskOffers);
        }
    }

    private void rotateWriterLocked() {
        if (activeWriteSegment == null) {
            return;
        }
        SpillSegment finished = activeWriteSegment;
        activeWriteSegment = null;
        try {
            finished.out.flush();
            finished.out.close();
            finished.out = null;
            if (finished.recordCount > 0L) {
                segments.addLast(finished);
            }
            else {
                deleteQuietly(finished.path);
            }
        }
        catch (IOException e) {
            ErrorReporter.report(e);
            spilledCount.addAndGet(-finished.recordCount);
            currentSpillBytes -= finished.bytesWritten;
            try { finished.out.close(); } catch (IOException ignored) { }
            deleteQuietly(finished.path);
        }
    }

    private void closeWriterLocked() {
        if (activeWriteSegment != null) {
            Path p = activeWriteSegment.path;
            try {
                if (activeWriteSegment.out != null) {
                    activeWriteSegment.out.close();
                }
            }
            catch (IOException ignored) {
            }
            activeWriteSegment = null;
            deleteQuietly(p);
        }
    }

    private SpillReader openReader(SpillSegment segment) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(segment.path), 32768));
        try {
            int magic = in.readInt();
            if (magic != SPILL_MAGIC || in.readByte() != SPILL_VERSION) throw new IOException("Corrupt spill header");
            return new SpillReader(segment, in);
        }
        catch (IOException failure) {
            in.close();
            throw failure;
        }
    }

    private void finishActiveReaderLocked() {
        if (activeReader == null) {
            return;
        }
        SpillSegment seg = activeReader.segment;
        long unread = Math.max(0L, seg.recordCount - activeReader.recordsRead);
        if (unread > 0L) {
            spilledCount.addAndGet(-unread);
        }
        currentSpillBytes = Math.max(0L, currentSpillBytes - seg.bytesWritten);
        closeReaderLocked();
        deleteQuietly(seg.path);
    }

    private void closeReaderLocked() {
        if (activeReader != null) {
            try {
                activeReader.in.close();
            }
            catch (IOException ignored) {
            }
            activeReader = null;
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            }
            catch (IOException ignored) {
            }
        }
    }

    static byte[] encodeRecord(ConsumerRecord record) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
            DataOutputStream out = new DataOutputStream(new java.io.OutputStream() {
                @Override public void write(int value) throws IOException {
                    if (baos.size() >= MAX_FRAME) throw new IOException("Spill frame too large");
                    baos.write(value);
                }
                @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (length > MAX_FRAME - baos.size()) throw new IOException("Spill frame too large");
                    baos.write(bytes, offset, length);
                }
            });
            out.writeLong(record.storageToken().getMostSignificantBits());
            out.writeLong(record.storageToken().getLeastSignificantBits());
            out.writeInt(record.id());

            String[] user = record.user();
            if (user == null) {
                out.writeInt(-1);
            }
            else {
                if (user.length > MAX_ELEMENTS) return null;
                out.writeInt(user.length);
                for (String u : user) {
                    writeNullableString(out, u);
                }
            }

            Object[] data = record.data();
            if (data == null) {
                out.writeInt(-1);
            }
            else {
                if (data.length > MAX_ELEMENTS) return null;
                out.writeInt(data.length);
                for (Object elem : data) {
                    if (!writeValue(out, elem, 0)) {
                        return null;
                    }
                }
            }

            if (!writeValue(out, record.object(), 0)) {
                return null;
            }
            out.flush();
            return baos.toByteArray();
        }
        catch (IOException e) {
            return null;
        }
    }

    static ConsumerRecord decodeRecord(byte[] bytes) {
        if (bytes == null || bytes.length > MAX_FRAME) return null;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            long msb = in.readLong();
            long lsb = in.readLong();
            UUID token = new UUID(msb, lsb);
            int id = in.readInt();

            int userLen = readArrayLength(in, true);
            String[] user = null;
            if (userLen >= 0) {
                user = new String[userLen];
                for (int i = 0; i < userLen; i++) {
                    user[i] = readNullableString(in);
                }
            }

            int dataLen = readArrayLength(in, true);
            Object[] data = null;
            if (dataLen >= 0) {
                data = new Object[dataLen];
                for (int i = 0; i < dataLen; i++) {
                    data[i] = readValue(in, 0);
                }
            }

            Object obj = readValue(in, 0);
            if (in.available() != 0) return null;
            return new ConsumerRecord(token, id, data, user, obj);
        }
        catch (IOException e) {
            return null;
        }
    }

    private static boolean writeValue(DataOutputStream out, Object val, int depth) throws IOException {
        if (depth > 6) {
            return false;
        }
        if (val == null) {
            out.writeByte(TAG_NULL);
            return true;
        }
        if (val instanceof String s) {
            out.writeByte(TAG_STRING);
            writeLengthPrefixedString(out, s);
            return true;
        }
        if (val instanceof Integer i) {
            out.writeByte(TAG_INT);
            out.writeInt(i);
            return true;
        }
        if (val instanceof Long l) {
            out.writeByte(TAG_LONG);
            out.writeLong(l);
            return true;
        }
        if (val instanceof Boolean b) {
            out.writeByte(TAG_BOOL);
            out.writeBoolean(b);
            return true;
        }
        if (val instanceof Material m) {
            out.writeByte(TAG_MATERIAL);
            out.writeUTF(m.name());
            return true;
        }
        if (val instanceof UUID u) {
            out.writeByte(TAG_UUID);
            out.writeLong(u.getMostSignificantBits());
            out.writeLong(u.getLeastSignificantBits());
            return true;
        }
        if (val instanceof Location loc) {
            out.writeByte(TAG_LOCATION);
            writeNullableString(out, loc.getWorld() != null ? loc.getWorld().getName() : null);
            out.writeInt(loc.getBlockX());
            out.writeInt(loc.getBlockY());
            out.writeInt(loc.getBlockZ());
            return true;
        }
        if (val instanceof QueuePayload qp) {
            out.writeByte(TAG_PAYLOAD);
            return writeValue(out, QueuePayload.primary(qp), depth + 1) && writeValue(out, QueuePayload.detail(qp), depth + 1);
        }
        if (val instanceof Object[] arr) {
            if (arr.length > MAX_ELEMENTS) return false;
            out.writeByte(TAG_OBJECT_ARRAY);
            out.writeInt(arr.length);
            for (Object e : arr) {
                if (!writeValue(out, e, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        return false; // Live unserializable object -> keep in memory
    }

    private static Object readValue(DataInputStream in, int depth) throws IOException {
        if (depth > 6) {
            throw new IOException("Excessive nesting depth in spill payload");
        }
        byte tag = in.readByte();
        switch (tag) {
            case TAG_NULL:
                return null;
            case TAG_STRING:
                return readLengthPrefixedString(in);
            case TAG_INT:
                return in.readInt();
            case TAG_LONG:
                return in.readLong();
            case TAG_BOOL:
                return in.readBoolean();
            case TAG_MATERIAL:
                return Material.getMaterial(in.readUTF());
            case TAG_UUID:
                return new UUID(in.readLong(), in.readLong());
            case TAG_LOCATION: {
                String worldName = readNullableString(in);
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                return new Location(resolveWorld(worldName), x, y, z);
            }
            case TAG_PAYLOAD: {
                Object primary = readValue(in, depth + 1);
                Object detail = readValue(in, depth + 1);
                return new QueuePayload(primary, detail);
            }
            case TAG_OBJECT_ARRAY: {
                int len = readArrayLength(in, false);
                Object[] arr = new Object[len];
                for (int i = 0; i < len; i++) {
                    arr[i] = readValue(in, depth + 1);
                }
                return arr;
            }
            default:
                throw new IOException("Unknown spill value tag: " + tag);
        }
    }

    private static int readArrayLength(DataInputStream in, boolean nullable) throws IOException {
        int length = in.readInt();
        if (length < (nullable ? -1 : 0) || length > MAX_ELEMENTS || length > in.available()) {
            throw new IOException("Invalid spill array length");
        }
        return length;
    }

    private static World resolveWorld(String worldName) {
        if (worldName == null || worldName.isEmpty()) {
            return null;
        }
        try {
            return Bukkit.getServer() != null ? Bukkit.getWorld(worldName) : null;
        }
        catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeNullableString(DataOutputStream out, String value) throws IOException {
        if (value == null) {
            out.writeBoolean(false);
        }
        else {
            out.writeBoolean(true);
            writeLengthPrefixedString(out, value);
        }
    }

    private static String readNullableString(DataInputStream in) throws IOException {
        return in.readBoolean() ? readLengthPrefixedString(in) : null;
    }

    private static void writeLengthPrefixedString(DataOutputStream out, String value) throws IOException {
        if (value.length() > 1024 * 1024) throw new IOException("String exceeds spill budget");
        byte[] utf = value.getBytes(StandardCharsets.UTF_8);
        if (utf.length > 1024 * 1024) throw new IOException("String exceeds spill budget");
        out.writeInt(utf.length);
        out.write(utf);
    }

    private static String readLengthPrefixedString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1024 * 1024 || len > in.available()) {
            throw new IOException("Invalid string length: " + len);
        }
        byte[] utf = in.readNBytes(len);
        if (utf.length < len) {
            throw new EOFException("Truncated string payload");
        }
        return new String(utf, StandardCharsets.UTF_8);
    }

    private static int clampPow2(int value, int min, int max) {
        int clamped = Math.max(min, Math.min(max, value));
        int pow2 = Integer.highestOneBit(clamped);
        if (pow2 < clamped) {
            pow2 <<= 1;
        }
        return Math.max(min, Math.min(max, pow2));
    }

    private static final class SpillSegment {
        final Path path;
        DataOutputStream out;
        long bytesWritten;
        long recordCount;

        final long firstDiskIndex;

        SpillSegment(Path path, DataOutputStream out, long firstDiskIndex) {
            this.firstDiskIndex = firstDiskIndex;
            this.path = path;
            this.out = out;
        }
    }

    private static final class SpillReader {
        final SpillSegment segment;
        final DataInputStream in;
        long recordsRead;

        SpillReader(SpillSegment segment, DataInputStream in) {
            this.segment = segment;
            this.in = in;
        }
    }
}
