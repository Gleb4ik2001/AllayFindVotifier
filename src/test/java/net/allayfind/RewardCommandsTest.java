package net.allayfind;

import org.junit.Test;

import java.util.*;

import static org.junit.Assert.*;

public class RewardCommandsTest {
    private final UUID player = UUID.randomUUID();
    private final VoteStorage.Reward reward = new VoteStorage.Reward(UUID.randomUUID().toString(), "player",
            Arrays.asList("give {player} diamond 1", "log {uuid} {vote_id}"));

    @Test public void placeholdersUseActualPlayerAndVote() {
        List<String> commands = new ArrayList<>();
        assertEquals("completed", AllayFindPlugin.runCommands(reward, "Player", player, commands::add));
        assertEquals(Arrays.asList("give Player diamond 1", "log " + player + " " + reward.id()), commands);
    }

    @Test public void failedCommandStopsRewardForManualCheck() {
        List<String> commands = new ArrayList<>();
        assertEquals("uncertain", AllayFindPlugin.runCommands(reward, "Player", player, command -> {
            commands.add(command);
            return false;
        }));
        assertEquals(1, commands.size());
        assertEquals("uncertain", AllayFindPlugin.runCommands(reward, "Player", player, command -> {
            throw new IllegalStateException();
        }));
    }

    @Test public void invalidNameCannotInjectCommands() {
        assertEquals("uncertain", AllayFindPlugin.runCommands(reward, "Player;op", player, command -> {
            throw new AssertionError("Command must not run");
        }));
    }
}
