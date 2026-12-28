package net.allayfind;

import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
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

    /** База в том виде, в котором её создавала версия 1.0.0. */
    private void createVersion1Database(String... extra) throws SQLException {
        try (Connection db = new org.sqlite.JDBC().connect("jdbc:sqlite:" + database, new Properties());
             Statement s = db.createStatement()) {
            s.executeUpdate("CREATE TABLE metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
            s.executeUpdate("CREATE TABLE votes (id TEXT PRIMARY KEY, nickname TEXT NOT NULL, commands TEXT NOT NULL, "
                    + "state TEXT NOT NULL DEFAULT 'pending', created TEXT NOT NULL)");
            s.executeUpdate("CREATE INDEX votes_state ON votes(state)");
            s.executeUpdate("INSERT INTO metadata VALUES ('scope', 'site/1#java')");
            String[] states = {"pending", "executing", "uncertain", "done"};
            for (String state : states) {
                s.executeUpdate("INSERT INTO votes VALUES ('" + (state.equals("pending") ? id : state)
                        + "', 'Player_1', '[\"old reward\",\"second\"]', '" + state + "', '2026-09-11T00:00:00Z')");
            }
            for (String sql : extra) s.executeUpdate(sql);
        }
    }

    @Test public void version1DatabaseKeepsVotesAndRewards() throws Exception {
        createVersion1Database();
        try (VoteStorage storage = open()) {
            assertEquals("completed=1, pending=1, processing=1, uncertain=1", storage.summary());
            assertEquals(Collections.singletonList("uncertain — Player_1"), storage.uncertainVotes());
            assertEquals(1, storage.recoverInterrupted());
            List<VoteStorage.Reward> rewards = storage.pendingFor("player_1");
            assertEquals(1, rewards.size());
            assertEquals(Arrays.asList("old reward", "second"), rewards.get(0).commands());
            // Сайт мог не получить подтверждение и прислать тот же голос ещё раз.
            assertEquals(0, storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("new")));
        }
        try (VoteStorage storage = open()) {
            assertEquals("completed=1, pending=1, uncertain=2", storage.summary());
        }
    }

    @Test public void failedMigrationLeavesVersion1DatabaseUntouched() throws Exception {
        createVersion1Database("CREATE TABLE votes_v1 (id TEXT)");
        for (int attempt = 0; attempt < 2; attempt++) {
            try (VoteStorage ignored = open()) {
                fail("Migration must fail");
            } catch (SQLException expected) { }
        }
        try (Connection db = new org.sqlite.JDBC().connect("jdbc:sqlite:" + database, new Properties());
             Statement s = db.createStatement()) {
            s.executeUpdate("DROP TABLE votes_v1");
        }
        try (VoteStorage storage = open()) { assertEquals(4, storage.countVotes()); }
    }

    @Test public void version1DatabaseOfAnotherServerIsRejected() throws Exception {
        createVersion1Database();
        try (VoteStorage ignored = new VoteStorage(database, "site/2")) {
            fail("Another server must not open this database");
        } catch (SQLException expected) { }
        try (VoteStorage storage = open()) { assertEquals(4, storage.countVotes()); }
    }

    @Test public void playersDoNotClaimEachOthersRewards() throws Exception {
        try (VoteStorage storage = open()) {
            storage.saveVotes(Collections.singletonList(vote), Collections.singletonList("reward"));
            assertTrue(storage.pendingFor("Other").isEmpty());
        }
    }
}
