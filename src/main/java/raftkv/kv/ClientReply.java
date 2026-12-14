package raftkv.kv;

/**
 * A server's answer to a {@link ClientRequest}.
 *
 * @param clientId the client the answer is for
 * @param sequence the request it answers
 * @param ok true if the command was executed (committed and applied); false means "I am not the
 *     leader": try {@code leaderHint}, or another server if it is null
 * @param value the result: the value read by a GET (null if the key is absent), else null
 * @param leaderHint who the server believes is leader, when {@code ok} is false
 */
public record ClientReply(
    String clientId, long sequence, boolean ok, String value, Integer leaderHint) {}
