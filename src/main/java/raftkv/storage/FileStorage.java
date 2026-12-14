package raftkv.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import raftkv.core.LogEntry;

/**
 * Durable storage in one append-only file, for real node processes ({@code raftkv.net}).
 *
 * <p>Every change (new term and vote, appended entries, a truncation) is one record:
 *
 * <pre>
 *   [payload length: int][CRC32 of payload: int][payload]
 * </pre>
 *
 * The payload starts with a type byte. Records are collected in memory and written, then forced to
 * disk with {@code FileChannel.force}, by {@link #sync()}, which RaftNode calls before it answers
 * anyone (ADR 0006). On open, the file is replayed record by record. A last record that is
 * incomplete or fails its checksum was being written during a crash: it is cut off. A bad record
 * before the end is real corruption: opening fails with {@link StorageCorruptedException}.
 */
public final class FileStorage implements Storage, AutoCloseable {
  static final String FILE_NAME = "raft-state.log";

  private static final byte TERM_AND_VOTE = 1;
  private static final byte APPEND = 2;
  private static final byte TRUNCATE = 3;
  private static final int HEADER_BYTES = 8; // length + CRC32
  private static final int NO_VOTE = -1;

  private final Path file;
  private final FileChannel channel;
  private final ByteArrayOutputStream unsynced = new ByteArrayOutputStream();

  // The state as of the last write, mirrored in memory.
  private long currentTerm = 0;
  private Integer votedFor = null;
  private final ArrayList<LogEntry> log = new ArrayList<>();
  private long recoveredBytesCut = 0;

  private FileStorage(Path file, FileChannel channel) {
    this.file = file;
    this.channel = channel;
  }

  /** Opens (or creates) the storage in {@code directory} and replays what is on disk. */
  public static FileStorage open(Path directory) {
    try {
      Files.createDirectories(directory);
      Path file = directory.resolve(FILE_NAME);
      FileChannel channel =
          FileChannel.open(
              file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      FileStorage storage = new FileStorage(file, channel);
      storage.recover();
      return storage;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // ---- Storage --------------------------------------------------------------------------------

  @Override
  public long currentTerm() {
    return currentTerm;
  }

  @Override
  public Integer votedFor() {
    return votedFor;
  }

  @Override
  public List<LogEntry> loadLog() {
    return new ArrayList<>(log);
  }

  @Override
  public void saveTermAndVote(long term, Integer votedFor) {
    this.currentTerm = term;
    this.votedFor = votedFor;
    writeRecord(out -> {
      out.writeByte(TERM_AND_VOTE);
      out.writeLong(term);
      out.writeInt(votedFor == null ? NO_VOTE : votedFor);
    });
  }

  @Override
  public void appendLog(List<LogEntry> entries) {
    for (LogEntry entry : entries) {
      if (entry.index() != log.size() + 1) {
        throw new IllegalArgumentException("entry " + entry.index() + " is not next in the log");
      }
      log.add(entry);
      writeRecord(out -> {
        out.writeByte(APPEND);
        out.writeLong(entry.term());
        out.writeLong(entry.index());
        writeString(out, entry.command());
      });
    }
  }

  @Override
  public void truncateLog(long fromIndex) {
    while (log.size() >= fromIndex) {
      log.remove(log.size() - 1);
    }
    writeRecord(out -> {
      out.writeByte(TRUNCATE);
      out.writeLong(fromIndex);
    });
  }

  /**
   * Writes the collected records at the end of the file and forces them to the device. One sync
   * covers everything written while handling one message (group commit).
   */
  @Override
  public void sync() {
    if (unsynced.size() == 0) {
      return;
    }
    try {
      ByteBuffer bytes = ByteBuffer.wrap(unsynced.toByteArray());
      channel.position(channel.size());
      while (bytes.hasRemaining()) {
        channel.write(bytes);
      }
      // force(false) = fdatasync on Linux: the data and the file length, not other metadata.
      channel.force(false);
      unsynced.reset();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public void close() {
    try {
      channel.close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** How many bytes of torn tail were cut off when the file was opened (for tests and logs). */
  public long recoveredBytesCut() {
    return recoveredBytesCut;
  }

  public Path file() {
    return file;
  }

  // ---- Record format --------------------------------------------------------------------------

  @FunctionalInterface
  private interface PayloadWriter {
    void write(DataOutputStream out) throws IOException;
  }

  private void writeRecord(PayloadWriter payloadWriter) {
    try {
      ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
      payloadWriter.write(new DataOutputStream(payloadBytes));
      byte[] payload = payloadBytes.toByteArray();
      CRC32 crc = new CRC32();
      crc.update(payload);
      DataOutputStream out = new DataOutputStream(unsynced);
      out.writeInt(payload.length);
      out.writeInt((int) crc.getValue());
      out.write(payload);
    } catch (IOException e) {
      throw new UncheckedIOException(e); // cannot happen: writing to memory
    }
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static String readString(DataInputStream in) throws IOException {
    byte[] bytes = new byte[in.readInt()];
    in.readFully(bytes);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  // ---- Recovery -------------------------------------------------------------------------------

  private void recover() throws IOException {
    ByteBuffer all = ByteBuffer.allocate((int) channel.size());
    channel.position(0);
    while (all.hasRemaining() && channel.read(all) >= 0) {
      // keep reading until the whole file is in memory
    }
    all.flip();
    long size = all.limit();
    long position = 0;
    while (position < size) {
      long remaining = size - position;
      if (remaining < HEADER_BYTES) {
        cutTornTail(position, size);
        return;
      }
      int length = all.getInt((int) position);
      int storedCrc = all.getInt((int) position + 4);
      long recordEnd = position + HEADER_BYTES + (long) length;
      if (length < 0 || recordEnd > size) {
        cutTornTail(position, size); // the last record was only partly written
        return;
      }
      byte[] payload = new byte[length];
      all.get((int) position + HEADER_BYTES, payload);
      CRC32 crc = new CRC32();
      crc.update(payload);
      if ((int) crc.getValue() != storedCrc) {
        if (recordEnd == size) {
          cutTornTail(position, size); // the last record is damaged: a torn write
          return;
        }
        throw new StorageCorruptedException(
            "checksum mismatch in the record at byte " + position + " of " + file);
      }
      replay(payload);
      position = recordEnd;
    }
  }

  private void cutTornTail(long position, long size) throws IOException {
    channel.truncate(position);
    channel.force(true);
    recoveredBytesCut = size - position;
  }

  private void replay(byte[] payload) throws IOException {
    DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
    byte type = in.readByte();
    switch (type) {
      case TERM_AND_VOTE -> {
        currentTerm = in.readLong();
        int vote = in.readInt();
        votedFor = vote == NO_VOTE ? null : vote;
      }
      case APPEND -> {
        long term = in.readLong();
        long index = in.readLong();
        String command = readString(in);
        if (index != log.size() + 1) {
          throw new StorageCorruptedException("entry " + index + " out of order in " + file);
        }
        log.add(new LogEntry(term, index, command));
      }
      case TRUNCATE -> {
        long fromIndex = in.readLong();
        while (log.size() >= fromIndex) {
          log.remove(log.size() - 1);
        }
      }
      default -> throw new StorageCorruptedException("unknown record type " + type + " in " + file);
    }
  }
}
