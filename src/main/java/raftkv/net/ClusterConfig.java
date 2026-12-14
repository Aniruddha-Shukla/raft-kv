package raftkv.net;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * Who is in the cluster and where to reach them: node id to host and port. Written as {@code
 * "0=127.0.0.1:7000,1=127.0.0.1:7001,2=127.0.0.1:7002"} on the command line, in an environment
 * variable, or in {@code config/cluster-3.txt}. Used by {@link NodeMain}, {@link KvClient} and the
 * benchmarks. The membership is fixed (no reconfiguration).
 */
public record ClusterConfig(TreeMap<Integer, Address> nodes) {

  /** Where one node listens. */
  public record Address(String host, int port) {
    @Override
    public String toString() {
      return host + ":" + port;
    }
  }

  public ClusterConfig {
    nodes = new TreeMap<>(nodes);
    if (nodes.isEmpty()) {
      throw new IllegalArgumentException("a cluster needs at least one node");
    }
  }

  /** Parses {@code "id=host:port,id=host:port,..."}. */
  public static ClusterConfig parse(String spec) {
    TreeMap<Integer, Address> nodes = new TreeMap<>();
    for (String part : spec.trim().split(",")) {
      String[] idAndAddress = part.trim().split("=");
      if (idAndAddress.length != 2) {
        throw new IllegalArgumentException("expected id=host:port, got '" + part + "'");
      }
      int colon = idAndAddress[1].lastIndexOf(':');
      if (colon < 0) {
        throw new IllegalArgumentException("expected host:port, got '" + idAndAddress[1] + "'");
      }
      int id = Integer.parseInt(idAndAddress[0].trim());
      String host = idAndAddress[1].substring(0, colon).trim();
      int port = Integer.parseInt(idAndAddress[1].substring(colon + 1).trim());
      if (nodes.put(id, new Address(host, port)) != null) {
        throw new IllegalArgumentException("node " + id + " is listed twice");
      }
    }
    return new ClusterConfig(nodes);
  }

  public List<Integer> ids() {
    return new ArrayList<>(nodes.keySet());
  }

  public Address address(int id) {
    Address address = nodes.get(id);
    if (address == null) {
      throw new IllegalArgumentException("node " + id + " is not in the cluster " + this);
    }
    return address;
  }

  /** The id after {@code id}, wrapping around: how clients move on to the next node. */
  public int next(int id) {
    Integer higher = nodes.higherKey(id);
    return higher != null ? higher : nodes.firstKey();
  }

  @Override
  public String toString() {
    StringBuilder text = new StringBuilder();
    for (var entry : nodes.entrySet()) {
      if (!text.isEmpty()) {
        text.append(',');
      }
      text.append(entry.getKey()).append('=').append(entry.getValue());
    }
    return text.toString();
  }
}
