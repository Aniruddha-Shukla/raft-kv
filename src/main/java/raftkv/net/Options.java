package raftkv.net;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Command-line options of the form {@code --name value} (or {@code --name=value}), with
 * environment-variable fallbacks. Shared by the command-line programs in {@code raftkv.net} and
 * {@code raftkv.bench}.
 */
public final class Options {
  private Options() {}

  /** Options go into the map; anything that is not an option is returned under key "". */
  public static TreeMap<String, String> parse(String[] args) {
    TreeMap<String, String> options = new TreeMap<>();
    List<String> rest = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if (!arg.startsWith("--")) {
        rest.add(arg);
        continue;
      }
      String body = arg.substring(2);
      int equals = body.indexOf('=');
      if (equals >= 0) {
        options.put(body.substring(0, equals), body.substring(equals + 1));
      } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
        options.put(body, args[++i]);
      } else {
        options.put(body, "true");
      }
    }
    options.put("", String.join(" ", rest));
    return options;
  }

  public static String require(TreeMap<String, String> options, String name, String envVar) {
    String value = optional(options, name, envVar, null);
    if (value == null) {
      throw new IllegalArgumentException("missing --" + name + " (or " + envVar + ")");
    }
    return value;
  }

  public static String optional(
      TreeMap<String, String> options, String name, String envVar, String fallback) {
    if (options.containsKey(name)) {
      return options.get(name);
    }
    String fromEnvironment = envVar == null ? null : System.getenv(envVar);
    return fromEnvironment != null && !fromEnvironment.isBlank() ? fromEnvironment : fallback;
  }
}
