package raftkv.core;

/** The three roles a Raft server can be in (Raft paper, section 5.1 and Figure 4). */
public enum Role {
  FOLLOWER,
  CANDIDATE,
  LEADER
}
