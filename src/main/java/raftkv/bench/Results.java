package raftkv.bench;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.Arrays;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Helpers shared by the benchmarks: the JSON mapper, a description of the machine (so every number
 * says where it was measured), and writing a results file.
 */
final class Results {
  static final ObjectMapper JSON = JsonMapper.builder().build();

  /**
   * Where a benchmark writes when no {@code -Pout} is given: the git-ignored {@code run/} folder,
   * so a trial run never overwrites the committed {@code bench/results/} files that the README
   * tables are built from. {@code scripts/run-benchmarks.sh} names those files explicitly.
   */
  static final String SCRATCH_DIR = "run/";

  private Results() {}

  /** A new results object with the date and the machine filled in. */
  static ObjectNode newResult(String benchmark) {
    ObjectNode result = JSON.createObjectNode();
    result.put("benchmark", benchmark);
    result.put("date", LocalDate.now().toString());
    ObjectNode machine = result.putObject("machine");
    machine.put("cpu", cpuName());
    machine.put("cpus", Runtime.getRuntime().availableProcessors());
    machine.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
    machine.put("arch", System.getProperty("os.arch"));
    machine.put("java", System.getProperty("java.version"));
    return result;
  }

  static void write(ObjectNode result, String file) throws IOException {
    Path path = Path.of(file);
    if (path.getParent() != null) {
      Files.createDirectories(path.getParent());
    }
    Files.writeString(
        path, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
    System.out.println("results written to " + path.toAbsolutePath());
  }

  /**
   * Watches for the machine going to sleep while something is measured. A background thread wakes
   * every 100 ms and keeps the longest wall-clock gap between two wake-ups. A laptop that sleeps in
   * the middle of a run (lid closed on battery) shows a gap of minutes, and between sleeps it runs
   * throttled; numbers from such a run describe a half-asleep machine, so the run is refused. This
   * happened once (BUILD_LOG Phase 8). The longest gap is also worth recording on its own: a gap of
   * a few seconds means the benchmark process itself was frozen, so a latency spike in the same run
   * came from the machine, not from the nodes.
   */
  static final class SleepWatch implements AutoCloseable {
    static final long MAX_GAP_MILLIS = 10_000; // far above any stall seen while awake (about 4 s)

    private final Thread thread;
    private volatile boolean running = true;
    private volatile long longestGapMillis = 0;

    SleepWatch() {
      thread = new Thread(this::watch, "sleep-watch");
      thread.setDaemon(true);
      thread.start();
    }

    private void watch() {
      long last = System.currentTimeMillis();
      while (running) {
        try {
          Thread.sleep(100);
        } catch (InterruptedException e) {
          return;
        }
        long now = System.currentTimeMillis();
        longestGapMillis = Math.max(longestGapMillis, now - last);
        last = now;
      }
    }

    long longestGapMillis() {
      return longestGapMillis;
    }

    /** Throws if the machine was asleep or frozen for more than 10 s since this watch started. */
    void requireAwake(String what) {
      if (longestGapMillis > MAX_GAP_MILLIS) {
        throw new IllegalStateException(
            what
                + ": the machine was asleep or frozen for "
                + longestGapMillis
                + " ms, so the results are discarded. Keep it awake (lid open, on power) and"
                + " run again.");
      }
    }

    @Override
    public void close() {
      running = false;
      thread.interrupt();
    }
  }

  /**
   * The median time of one {@code FileChannel.force(false)} after a small append, over 200 tries,
   * in a scratch file under {@code run/}: what one sync costs on this machine's disk.
   */
  static double medianFsyncMillis() throws IOException {
    Path file = Path.of("run", "fsync-probe.bin");
    Files.createDirectories(file.getParent());
    double[] samples = new double[200];
    try (FileChannel channel =
        FileChannel.open(
            file,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      ByteBuffer record = ByteBuffer.allocate(100);
      for (int i = 0; i < samples.length; i++) {
        record.clear();
        channel.write(record);
        long start = System.nanoTime();
        channel.force(false);
        samples[i] = (System.nanoTime() - start) / 1e6;
      }
    } finally {
      Files.deleteIfExists(file);
    }
    Arrays.sort(samples);
    return Math.round(samples[samples.length / 2] * 100) / 100.0;
  }

  /** Milliseconds with two decimals, from nanoseconds or microseconds. */
  static double millis(double value, double unitsPerMilli) {
    return Math.round(value / unitsPerMilli * 100) / 100.0;
  }

  /** The CPU's name where the OS tells us (macOS and Linux), else the architecture. */
  private static String cpuName() {
    try {
      if (System.getProperty("os.name").startsWith("Mac")) {
        Process p = new ProcessBuilder("sysctl", "-n", "machdep.cpu.brand_string").start();
        try (BufferedReader out =
            new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
          String line = out.readLine();
          if (line != null && !line.isBlank()) {
            return line.trim();
          }
        }
      }
      Path cpuinfo = Path.of("/proc/cpuinfo");
      if (Files.exists(cpuinfo)) {
        for (String line : Files.readAllLines(cpuinfo)) {
          if (line.startsWith("model name")) {
            return line.substring(line.indexOf(':') + 1).trim();
          }
        }
      }
    } catch (IOException e) {
      // fall through
    }
    return System.getProperty("os.arch");
  }
}
