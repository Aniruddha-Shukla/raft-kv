package raftkv.kv;

/**
 * One client request, as stored in the Raft log. Every request carries the client's id and a
 * sequence number that grows by one per new request; a retry reuses the same number, which is what
 * lets the state machine recognize duplicates (ADR 0007).
 *
 * @param clientId who sent it
 * @param sequence the client's request number (1, 2, 3, ...)
 * @param op what to do
 * @param key the key
 * @param value the value for PUT and APPEND, else null
 */
public record KvCommand(String clientId, long sequence, Op op, String key, String value) {}
