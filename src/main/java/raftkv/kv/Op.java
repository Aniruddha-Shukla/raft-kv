package raftkv.kv;

/** The operations of the key-value store. */
public enum Op {
  /** Returns the value of a key (null if absent). */
  GET,
  /** Sets the value of a key. */
  PUT,
  /** Removes a key. */
  DELETE,
  /**
   * Adds text to the end of a key's value (an absent key counts as ""). Unlike PUT, applying an
   * APPEND twice leaves visible evidence, which makes duplicate execution easy to detect.
   */
  APPEND
}
