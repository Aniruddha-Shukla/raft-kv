package raftkv.storage;

/**
 * Thrown by {@link FileStorage} when a record in the middle of the file fails its checksum. A torn
 * last record is normal after a crash and is cut off; damage before the end means data the server
 * may have promised to others is gone, so the server must not start (ADR 0006).
 */
public final class StorageCorruptedException extends RuntimeException {
  public StorageCorruptedException(String message) {
    super(message);
  }
}
