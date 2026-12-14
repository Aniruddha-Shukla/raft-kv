package raftkv.kv;

/** Sent by a client to a server: please execute this command. */
public record ClientRequest(KvCommand command) {}
