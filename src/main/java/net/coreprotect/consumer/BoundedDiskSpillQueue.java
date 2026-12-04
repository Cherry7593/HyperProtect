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
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.jctools.queues.MpscChunkedArrayQueue;

import net.coreprotect.utility.ErrorReporter;

/**
 * Lock-free bounded MPSC queue backed by JCTools {@link MpscChunkedArrayQueue}
 * with automatic binary disk spill and recovery when the in-memory budget is exceeded.
 *
 * <p>Capacity scales proportionally to {@code Runtime.getRuntime().maxMemory()} with
 * safe min/max clamping (no hardcoded sizes). Under extreme disk-full overload,
 * {@code #} machine events are shed first while real player events and rollback
 * publications are never dropped.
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
    private static final byte TAG_BLOCK_SNAPSHOT = 7;
    private static final byte TAG_PAYLOAD = 8;
    private static final byte TAG_OBJECT_ARRAY = 9;
    private static final byte TAG_UUID = 10;

    public enum OfferOutcome {
        ENQUEUED_MEMORY,
        ENQUEUED_PRIORITY,
        SPILLED_DISK,
        DROPPED_MACHINE_OVERLOAD
    }

    /**
     * Lightweight detached block snapshot restored when a BlockState record is spilled to disk.
     */
    public record SpilledBlockSnapshot(String worldName, int x, int y, int z, Material material, String blockData) {
        public Location toLocation() {
            World world = resolveWorld(worldName);
            return new Location(world, x, y, z);
        }
    }

    private final MpscChunkedArrayQueue<ConsumerRecord> mpscQueue;
    private final ConcurrentLinkedDeque<ConsumerRecord> priorityQueue = new ConcurrentLinkedDeque<>();
    private final int maxInMemoryCapacity;
    private final int recoveryLowWatermark;

    private final Path spillDirectory;
    private volatile long maxSpillBytes;
    private final Object spillLock = new Object();
    private final Deque<SpillSegment> segments = new ArrayDeque<>();
    private SpillSegment activeWriteSegment;
    private SpillReader activeReader;
    private long nextSegmentId = 1L;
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
        this.recoveryLowWatermark = Math.max(4, clampedMax / 2);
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

    public long maxSpillBytes() {
        return maxSpillBytes;
    }

    public void setMaxSpillBytes(long maxSpillBytes) {
        this.maxSpillBytes = Math.max(0L, maxSpillBytes);
    }

    /**
     * Enqueues a record without global locking on the hot path.
     *
     * @param record         the consumer record
     * @param priorityFirst  whether this record must bypass normal FIFO order (e.g. rollback retry)
     * @param critical       true for rollback publications or player events that must never be dropped
     */
    public OfferOutcome offer(ConsumerRecord record, boolean priorityFirst, boolean critical) {
        Objects.requireNonNull(record, "record");
        if (priorityFirst) {
            priorityQueue.addFirst(record);
            priorityCount.incrementAndGet();
            return OfferOutcome.ENQUEUED_PRIORITY;
        }

        // Fast wait-free MPSC path
        if (mpscQueue.offer(record)) {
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

        // Critical / player event fallback: retain in priority overflow queue so zero player events are lost
        priorityQueue.addLast(record);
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

        int drained = 0;

        // 1. Priority / critical overflow queue first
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

        // 3. Recover spilled records from disk when in-memory queue is below low watermark
        if (drained < maxBatch && spilledCount.get() > 0L && mpscQueue.size() < recoveryLowWatermark) {
            int remaining = maxBatch - drained;
            drained += drainSpilledFromDisk(sink, remaining);
        }

        return drained;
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
        return priorityQueue.isEmpty() && mpscQueue.isEmpty() && spilledCount.get() <= 0L;
    }

    /**
     * Clears all in-memory records and deletes any disk spill segments.
     */
    public void clear() {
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
        }
    }

    private boolean trySpillToDisk(ConsumerRecord record) {
        byte[] encoded = encodeRecord(record);
        if (encoded == null) {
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
                spilledCount.incrementAndGet();
                return true;
            }
            catch (IOException e) {
                ErrorReporter.report(e);
                return false;
            }
        }
    }

    private int drainSpilledFromDisk(Consumer<ConsumerRecord> sink, int limit) {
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

                try {
                    int len;
                    try {
                        len = activeReader.in.readInt();
                    }
                    catch (EOFException eof) {
                        finishActiveReaderLocked();
                        continue;
                    }
                    if (len <= 0 || len > 4 * 1024 * 1024) {
                        finishActiveReaderLocked();
                        continue;
                    }
                    byte[] payload = activeReader.in.readNBytes(len);
                    if (payload.length < len) {
                        finishActiveReaderLocked();
                        continue;
                    }
                    ConsumerRecord decoded = decodeRecord(payload);
                    activeReader.recordsRead++;
                    spilledCount.decrementAndGet();
                    if (decoded != null) {
                        recoveredCount.incrementAndGet();
                        sink.accept(decoded);
                        count++;
                    }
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
            long id = nextSegmentId++;
            Path file = spillDirectory.resolve(String.format(Locale.ROOT, "spill-%06d.bin", id));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file), 32768));
            out.writeInt(SPILL_MAGIC);
            out.writeByte(SPILL_VERSION);
            activeWriteSegment = new SpillSegment(file, out);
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
        int magic = in.readInt();
        byte version = in.readByte();
        if (magic != SPILL_MAGIC || version != SPILL_VERSION) {
            in.close();
            throw new IOException("Corrupt spill segment header: " + segment.path);
        }
        return new SpillReader(segment, in);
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
            DataOutputStream out = new DataOutputStream(baos);
            out.writeLong(record.storageToken().getMostSignificantBits());
            out.writeLong(record.storageToken().getLeastSignificantBits());
            out.writeInt(record.id());

            String[] user = record.user();
            if (user == null) {
                out.writeInt(-1);
            }
            else {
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
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
            long msb = in.readLong();
            long lsb = in.readLong();
            UUID token = new UUID(msb, lsb);
            int id = in.readInt();

            int userLen = in.readInt();
            String[] user = null;
            if (userLen >= 0) {
                user = new String[userLen];
                for (int i = 0; i < userLen; i++) {
                    user[i] = readNullableString(in);
                }
            }

            int dataLen = in.readInt();
            Object[] data = null;
            if (dataLen >= 0) {
                data = new Object[dataLen];
                for (int i = 0; i < dataLen; i++) {
                    data[i] = readValue(in, 0);
                }
            }

            Object obj = readValue(in, 0);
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
        if (val instanceof BlockState bs) {
            out.writeByte(TAG_BLOCK_SNAPSHOT);
            writeNullableString(out, bs.getWorld() != null ? bs.getWorld().getName() : null);
            out.writeInt(bs.getX());
            out.writeInt(bs.getY());
            out.writeInt(bs.getZ());
            out.writeUTF(bs.getType().name());
            String bd = null;
            try {
                bd = bs.getBlockData() != null ? bs.getBlockData().getAsString() : null;
            }
            catch (Throwable ignored) {
            }
            writeNullableString(out, bd);
            return true;
        }
        if (val instanceof SpilledBlockSnapshot snap) {
            out.writeByte(TAG_BLOCK_SNAPSHOT);
            writeNullableString(out, snap.worldName());
            out.writeInt(snap.x());
            out.writeInt(snap.y());
            out.writeInt(snap.z());
            out.writeUTF(snap.material() != null ? snap.material().name() : Material.AIR.name());
            writeNullableString(out, snap.blockData());
            return true;
        }
        if (val instanceof QueuePayload qp) {
            out.writeByte(TAG_PAYLOAD);
            return writeValue(out, QueuePayload.primary(qp), depth + 1) && writeValue(out, QueuePayload.detail(qp), depth + 1);
        }
        if (val instanceof Object[] arr) {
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
            case TAG_BLOCK_SNAPSHOT: {
                String worldName = readNullableString(in);
                int x = in.readInt();
                int y = in.readInt();
                int z = in.readInt();
                Material mat = Material.getMaterial(in.readUTF());
                String bd = readNullableString(in);
                return new SpilledBlockSnapshot(worldName, x, y, z, mat, bd);
            }
            case TAG_PAYLOAD: {
                Object primary = readValue(in, depth + 1);
                Object detail = readValue(in, depth + 1);
                return new QueuePayload(primary, detail);
            }
            case TAG_OBJECT_ARRAY: {
                int len = in.readInt();
                if (len < 0 || len > 4096) {
                    throw new IOException("Invalid array length: " + len);
                }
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
        byte[] utf = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf.length);
        out.write(utf);
    }

    private static String readLengthPrefixedString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1024 * 1024) {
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

        SpillSegment(Path path, DataOutputStream out) {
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
