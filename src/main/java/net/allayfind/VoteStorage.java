package net.allayfind;

import com.google.gson.Gson;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

public final class VoteStorage implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private final Connection connection;

    public static final class Reward {
        private final String id;
        private final String nickname;
        private final List<String> commands;
        public Reward(String id, String nickname, List<String> commands) {
            this.id = id;
            this.nickname = nickname;
            this.commands = commands;
        }
        public String id() { return id; }
        public String nickname() { return nickname; }
        public List<String> commands() { return commands; }
    }

    public VoteStorage(Path file, String scope) throws SQLException {
        connection = new org.sqlite.JDBC().connect(
                "jdbc:sqlite:" + file.toAbsolutePath(), new Properties());
        try {
            initialize(scope);
        } catch (SQLException | RuntimeException error) {
            connection.close();
            throw error;
        }
    }

    // Старые серверы подставляют свою SQLite вместо встроенной в плагин (в 1.8 это 3.7.2),
    // поэтому SQL должен быть понятен и ей: например, без ON CONFLICT ... DO NOTHING.
    private void initialize(String scope) throws SQLException {
        try (Statement s = connection.createStatement()) {
            s.execute("PRAGMA busy_timeout = 5000");
            s.execute("PRAGMA journal_mode = WAL");
            s.execute("PRAGMA synchronous = FULL");
            s.execute("CREATE TABLE IF NOT EXISTS metadata (name TEXT PRIMARY KEY, value TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS votes ( id TEXT PRIMARY KEY, nickname TEXT NOT NULL, edition TEXT NOT NULL, created_at TEXT NOT NULL, state TEXT NOT NULL DEFAULT 'pending', commands_json TEXT )");
        }
        try (PreparedStatement s = connection.prepareStatement(
                "INSERT OR IGNORE INTO metadata(name,value) VALUES ('scope',?)")) {
            s.setString(1, scope);
            s.executeUpdate();
        }
        try (Statement s = connection.createStatement();
             ResultSet r = s.executeQuery("SELECT value FROM metadata WHERE name='scope'")) {
            if (!r.next() || !scope.equals(r.getString(1))) {
                throw new SQLException("База принадлежит другому сайту или ID сервера.");
            }
        }
        boolean hasCommands = false;
        try (Statement s = connection.createStatement();
             ResultSet r = s.executeQuery("PRAGMA table_info(votes)")) {
            while (r.next()) {
                if ("commands_json".equals(r.getString("name"))) hasCommands = true;
            }
        }
        if (!hasCommands) {
            try (Statement s = connection.createStatement()) {
                s.execute("ALTER TABLE votes ADD COLUMN commands_json TEXT");
            }
        }
        try (Statement s = connection.createStatement()) {
            s.execute("CREATE INDEX IF NOT EXISTS votes_reward_queue ON votes(state, nickname COLLATE NOCASE, created_at)");
        }
    }

    // Вызывается один раз при запуске, а не при каждом открытии соединения.
    public int recoverInterrupted() throws SQLException {
        try (Statement s = connection.createStatement()) {
            return s.executeUpdate("UPDATE votes SET state='uncertain' WHERE state='processing'");
        }
    }

    public void snapshotLegacyRewards(List<String> commands) throws SQLException {
        if (commands.isEmpty()) return;
        try (PreparedStatement s = connection.prepareStatement(
                "UPDATE votes SET commands_json=? WHERE state='pending' AND commands_json IS NULL")) {
            s.setString(1, JSON.toJson(commands));
            s.executeUpdate();
        }
    }

    public int saveVotes(List<VoteRecord> votes, List<String> commands) throws SQLException {
        if (commands.isEmpty()) throw new IllegalArgumentException("Список наград пуст.");
        connection.setAutoCommit(false);
        try (PreparedStatement s = connection.prepareStatement("INSERT OR IGNORE INTO votes(id,nickname,edition,created_at,commands_json) VALUES (?,?,?,?,?)")) {
            int inserted = 0;
            String snapshot = JSON.toJson(commands);
            for (VoteRecord vote : votes) {
                s.setString(1, vote.id().toString());
                s.setString(2, vote.nickname());
                s.setString(3, vote.edition());
                s.setString(4, vote.createdAt().toString());
                s.setString(5, snapshot);
                inserted += s.executeUpdate();
            }
            connection.commit();
            return inserted;
        } catch (SQLException | RuntimeException error) {
            connection.rollback();
            throw error;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    // Ищем по онлайн-игроку, чтобы офлайн-голоса не блокировали очередь.
    public List<Reward> pendingFor(String nickname) throws SQLException {
        List<Reward> rewards = new ArrayList<>();
        try (PreparedStatement s = connection.prepareStatement("SELECT id,nickname,commands_json FROM votes WHERE state='pending' AND nickname=? COLLATE NOCASE AND commands_json IS NOT NULL ORDER BY created_at,id LIMIT 10")) {
            s.setString(1, nickname);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    String[] commands = JSON.fromJson(r.getString("commands_json"), String[].class);
                    rewards.add(new Reward(r.getString("id"), r.getString("nickname"),
                            Collections.unmodifiableList(new ArrayList<>(Arrays.asList(commands)))));
                }
            }
        }
        return rewards;
    }

    public boolean transition(String id, String expected, String next) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(
                "UPDATE votes SET state=? WHERE id=? AND state=?")) {
            s.setString(1, next);
            s.setString(2, id);
            s.setString(3, expected);
            return s.executeUpdate() == 1;
        }
    }

    public int countVotes() throws SQLException {
        try (Statement s = connection.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM votes")) {
            r.next();
            return r.getInt(1);
        }
    }

    public String summary() throws SQLException {
        List<String> counts = new ArrayList<>();
        try (Statement s = connection.createStatement();
             ResultSet r = s.executeQuery("SELECT state,COUNT(*) FROM votes GROUP BY state ORDER BY state")) {
            while (r.next()) counts.add(r.getString(1) + "=" + r.getInt(2));
        }
        return counts.isEmpty() ? "База пуста." : String.join(", ", counts);
    }

    public List<String> uncertainVotes() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement s = connection.createStatement();
             ResultSet r = s.executeQuery("SELECT id,nickname FROM votes WHERE state='uncertain' ORDER BY created_at LIMIT 20")) {
            while (r.next()) result.add(r.getString(1) + " — " + r.getString(2));
        }
        return result;
    }

    @Override public void close() throws SQLException { connection.close(); }
}
