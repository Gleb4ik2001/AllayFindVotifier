package net.allayfind;

import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

import static org.junit.Assert.*;

public class VoteStorageTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();
    private final VoteRecord vote = new VoteRecord(UUID.randomUUID(), "Player_1", "java", Instant.now());
    private final String id = vote.id().toString();
    private Path database;

    @Before public void prepare() { database = folder.getRoot().toPath().resolve("votes.db"); }

    private VoteStorage open() throws SQLException { return new VoteStorage(database, "site/1"); }

    @Test public void duplicateDeliveryNeverCreatesSecondReward() throws Exception {
        try (VoteStorage storage = open()) {
            assertEquals(1, storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("first")));
            assertEquals(0, storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("second")));
            List<VoteStorage.Reward> rewards = storage.pendingFor("player_1");
            assertEquals(1, rewards.size());
            assertEquals(Collections.singletonList("first"), rewards.get(0).commands());
            assertTrue(storage.transition(id, "pending", "processing"));
            assertFalse(storage.transition(id, "pending", "processing"));
            assertTrue(storage.transition(id, "processing", "completed"));
            assertEquals(0, storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("second")));
            assertTrue(storage.pendingFor("Player_1").isEmpty());
            assertEquals(1, storage.countVotes());
        }
    }

    @Test public void interruptedRewardIsNotRetriedAfterRestart() throws Exception {
        try (VoteStorage storage = open()) {
            storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("reward"));
        }
        try (VoteStorage storage = open()) {
            assertEquals(1, storage.pendingFor("Player_1").size());
            storage.transition(id, "pending", "processing");
        }
        try (VoteStorage storage = open()) {
            assertEquals(1, storage.recoverInterrupted());
            assertTrue(storage.pendingFor("Player_1").isEmpty());
            assertEquals("uncertain=1", storage.summary());
            assertEquals(1, storage.uncertainVotes().size());
            assertTrue(storage.transition(id, "uncertain", "pending"));
            assertEquals(1, storage.pendingFor("Player_1").size());
        }
    }

    @Test public void databaseCannotBeReusedForDifferentServer() throws Exception {
        open().close();
        try (VoteStorage ignored = new VoteStorage(database, "site/2")) {
            fail("Another server must not open this database");
        } catch (SQLException expected) { }
    }

    @Test public void playersDoNotClaimEachOthersRewards() throws Exception {
        try (VoteStorage storage = open()) {
            storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("reward"));
            assertTrue(storage.pendingFor("Other").isEmpty());
        }
    }
}
