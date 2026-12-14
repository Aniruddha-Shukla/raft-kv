package raftkv.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;

/**
 * Length-prefixed frames on a TCP stream: a 4-byte big-endian length, then that many bytes of
 * payload (one JSON message, see {@link WireCodec}). TCP delivers a byte stream, not messages, so
 * the length is what tells the reader where one message ends (ADR 0011). Used by every connection
 * in {@link NodeRuntime}, {@link PeerLink} and {@link KvClient}.
 */
public final class Frames {
  /** Larger frames are refused: a corrupt or hostile length must not make us allocate gigabytes. */
  public static final int MAX_FRAME_BYTES = 64 * 1024 * 1024;

  private Frames() {}

  /** Writes one frame (not flushed, so several can go out in one flush). */
  public static void write(DataOutputStream out, byte[] payload) throws IOException {
    out.writeInt(payload.length);
    out.write(payload);
  }

  /** Reads one frame; returns null if the stream ended cleanly before a new frame. */
  public static byte[] read(DataInputStream in) throws IOException {
    int length;
    try {
      length = in.readInt();
    } catch (EOFException endOfStream) {
      return null;
    }
    if (length < 0 || length > MAX_FRAME_BYTES) {
      throw new IOException("bad frame length " + length);
    }
    byte[] payload = new byte[length];
    in.readFully(payload);
    return payload;
  }
}
