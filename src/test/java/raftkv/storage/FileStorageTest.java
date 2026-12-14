package raftkv.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import raftkv.core.LogEntry;
import raftkv.core.Snapshot;

/** Phase 4 acceptance check 3: FileStorage round trips, torn tails and flipped bytes. */
class FileStorageTest {
  @TempDir Path dir;

  private static LogEntry e(long term, long index) {
    return new LogEntry(term, index, "cmd-" + index + " ✓"); // non-ASCII on purpose
  }

  /** Writes term 3 / vote 2, entries 1..3, truncation from 3, entry 3 again; all synced. */
  private void writeSample() {
    try (FileStorage storage = FileStorage.open(dir)) {
      storage.saveTermAndVote(3, 2);
      storage.appendLog(List.of(e(1, 1), e(2, 2), e(2, 3)));
      storage.truncateLog(3);
      storage.appendLog(List.of(e(3, 3)));
      storage.sync();
    }
  }

  private Path file() {
    return dir.resolve(FileStorage.FILE_NAME);
  }

  @Test
  void restartReadsBackExactlyWhatWasWritten() {
    writeSample();
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.currentTerm()).isEqualTo(3);
      assertThat(reopened.votedFor()).isEqualTo(2);
      assertThat(reopened.loadLog()).containsExactly(e(1, 1), e(2, 2), e(3, 3));
      assertThat(reopened.recoveredBytesCut()).isZero();
    }
  }

  @Test
  void noVoteIsStoredAsNull() {
    try (FileStorage storage = FileStorage.open(dir)) {
      storage.saveTermAndVote(7, null);
      storage.sync();
    }
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.currentTerm()).isEqualTo(7);
      assertThat(reopened.votedFor()).isNull();
    }
  }

  @Test
  void writesThatWereNeverSyncedAreNotOnDisk() {
    FileStorage storage = FileStorage.open(dir);
    storage.saveTermAndVote(1, 0);
    storage.sync();
    storage.saveTermAndVote(2, 1); // the process "dies" before sync
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.currentTerm()).isEqualTo(1);
      assertThat(reopened.votedFor()).isEqualTo(0);
    }
    storage.close();
  }

  @Test
  void truncatedLastRecordIsCutAndEverythingBeforeItSurvives() throws IOException {
    writeSample();
    byte[] bytes = Files.readAllBytes(file());
    Files.write(file(), java.util.Arrays.copyOf(bytes, bytes.length - 5)); // torn write
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadLog()).containsExactly(e(1, 1), e(2, 2)); // last append is gone
      assertThat(reopened.recoveredBytesCut()).isPositive();
      // The file is usable again: new records go after the cut.
      reopened.appendLog(List.of(e(4, 3)));
      reopened.sync();
    }
    try (FileStorage again = FileStorage.open(dir)) {
      assertThat(again.loadLog()).containsExactly(e(1, 1), e(2, 2), e(4, 3));
      assertThat(again.recoveredBytesCut()).isZero();
    }
  }

  @Test
  void aHeaderCutInHalfIsCut() throws IOException {
    writeSample();
    byte[] bytes = Files.readAllBytes(file());
    byte[] withHalfHeader = java.util.Arrays.copyOf(bytes, bytes.length + 3); // 3 zero bytes
    Files.write(file(), withHalfHeader);
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadLog()).hasSize(3);
      assertThat(reopened.recoveredBytesCut()).isEqualTo(3);
    }
  }

  @Test
  void flippedByteInTheLastRecordIsDetectedAndCut() throws IOException {
    writeSample();
    byte[] bytes = Files.readAllBytes(file());
    bytes[bytes.length - 2] ^= 0x40; // inside the payload of the last record
    Files.write(file(), bytes);
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadLog()).containsExactly(e(1, 1), e(2, 2));
      assertThat(reopened.recoveredBytesCut()).isPositive();
    }
  }

  @Test
  void flippedByteBeforeTheLastRecordRefusesToStart() throws IOException {
    writeSample();
    byte[] bytes = Files.readAllBytes(file());
    bytes[12] ^= 0x01; // inside the payload of the first record (term and vote)
    Files.write(file(), bytes);
    assertThatThrownBy(() -> FileStorage.open(dir))
        .isInstanceOf(StorageCorruptedException.class)
        .hasMessageContaining("checksum mismatch in the record at byte 0");
  }

  @Test
  void aSnapshotReplacesTheEntriesItCoversAndSurvivesARestart() {
    try (FileStorage storage = FileStorage.open(dir)) {
      storage.saveTermAndVote(2, 1);
      storage.appendLog(List.of(e(1, 1), e(1, 2), e(2, 3), e(2, 4)));
      storage.sync();
      storage.saveSnapshot(new Snapshot(2, 1, "state at 2"));
      storage.appendLog(List.of(e(2, 5)));
      storage.sync();
    }
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadSnapshot()).isEqualTo(new Snapshot(2, 1, "state at 2"));
      assertThat(reopened.loadLog()).containsExactly(e(2, 3), e(2, 4), e(2, 5));
      assertThat(reopened.currentTerm()).isEqualTo(2);
      assertThat(reopened.votedFor()).isEqualTo(1);
    }
  }

  @Test
  void aSnapshotPastTheEndAfterATruncationLeavesAnEmptyLog() {
    // The InstallSnapshot path when the follower's log conflicts: truncate, then save.
    try (FileStorage storage = FileStorage.open(dir)) {
      storage.appendLog(List.of(e(1, 1), e(1, 2), e(1, 3)));
      storage.sync();
      storage.truncateLog(3);
      storage.saveSnapshot(new Snapshot(7, 3, "s7"));
      storage.appendLog(List.of(e(3, 8)));
      storage.sync();
    }
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadSnapshot().lastIncludedIndex()).isEqualTo(7);
      assertThat(reopened.loadLog()).containsExactly(e(3, 8));
    }
  }

  @Test
  void snapshotsKeepTheFileSmall() {
    long biggest = 0;
    try (FileStorage storage = FileStorage.open(dir)) {
      for (long index = 1; index <= 1_000; index++) {
        storage.appendLog(List.of(e(1, index)));
        storage.sync();
        if (index % 100 == 0) {
          storage.saveSnapshot(new Snapshot(index, 1, "count=" + index));
        }
        biggest = Math.max(biggest, storage.fileSize());
      }
    }
    // 100 entries of about 40 bytes each, plus the snapshot and term records.
    assertThat(biggest).isLessThan(6_000);
  }

  @Test
  void aRewriteThatCrashedBeforeItsRenameIsIgnored() throws IOException {
    writeSample();
    Files.writeString(dir.resolve(FileStorage.FILE_NAME + ".tmp"), "half-written snapshot file");
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadSnapshot()).isNull();
      assertThat(reopened.loadLog()).containsExactly(e(1, 1), e(2, 2), e(3, 3));
    }
    assertThat(dir.resolve(FileStorage.FILE_NAME + ".tmp")).doesNotExist();
  }

  @Test
  void aTornWriteAfterASnapshotIsStillCut() throws IOException {
    try (FileStorage storage = FileStorage.open(dir)) {
      storage.appendLog(List.of(e(1, 1), e(1, 2)));
      storage.saveSnapshot(new Snapshot(1, 1, "s1"));
      storage.appendLog(List.of(e(1, 3)));
      storage.sync();
    }
    byte[] bytes = Files.readAllBytes(file());
    Files.write(file(), java.util.Arrays.copyOf(bytes, bytes.length - 3));
    try (FileStorage reopened = FileStorage.open(dir)) {
      assertThat(reopened.loadSnapshot()).isEqualTo(new Snapshot(1, 1, "s1"));
      assertThat(reopened.loadLog()).containsExactly(e(1, 2)); // entry 3 was torn
      assertThat(reopened.recoveredBytesCut()).isPositive();
    }
  }
}
