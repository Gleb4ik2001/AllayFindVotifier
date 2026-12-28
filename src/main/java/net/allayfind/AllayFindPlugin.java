package net.allayfind;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

public final class AllayFindPlugin extends JavaPlugin {
    private final AtomicBoolean checkInProgress = new AtomicBoolean();
    private MainThread mainThread;
    private ScheduledExecutorService worker;
    private ScheduledExecutorService network;
    private volatile boolean running;
    private volatile Settings settings;
    // Следующие поля используются только одним фоновым потоком.
    private volatile boolean ready;
    private volatile boolean rewardsPaused;
    private volatile String rewardStatus = "Подготовка базы";
    private volatile String lastPollError = "нет";
    private volatile java.time.Instant lastPollSuccess;
    // Расписание опроса изменяется только в network.
    private ScheduledFuture<?> automaticPoll;
    private FileChannel lockChannel;
    private FileLock databaseLock;
    private Path databaseFile;

    private static final class Settings {
        private final String siteUrl;
        private final long serverId;
        private final String token;
        private final boolean allowLocalHttp;
        private final String scope;
        private final List<String> commands;
        private final int pollSeconds;
        Settings(String siteUrl, long serverId, String token,
                 boolean allowLocalHttp, String scope,
                 List<String> commands, int pollSeconds) {
            this.siteUrl = siteUrl;
            this.serverId = serverId;
            this.token = token;
            this.allowLocalHttp = allowLocalHttp;
            this.scope = scope;
            this.commands = commands;
            this.pollSeconds = pollSeconds;
        }
        public String siteUrl() { return siteUrl; }
        public long serverId() { return serverId; }
        public String token() { return token; }
        public boolean allowLocalHttp() { return allowLocalHttp; }
        public String scope() { return scope; }
        public List<String> commands() { return commands; }
        public int pollSeconds() { return pollSeconds; }
    }
    private static final class OnlinePlayer {
        private final UUID id;
        private final String name;
        OnlinePlayer(UUID id, String name) {
            this.id = id;
            this.name = name;
        }
        public UUID id() { return id; }
        public String name() { return name; }
    }

    @Override public void onEnable() {
        mainThread = new MainThread(this);
        saveDefaultConfig();
        try {
            settings = readSettings();
        } catch (RuntimeException error) {
            getLogger().severe("Проверь site-url, server-id, api-token, reward-commands и poll-seconds (15–3600) в config.yml.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        databaseFile = getDataFolder().toPath().resolve("votes.db");
        running = true;
        network = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "AllayFind-network");
            thread.setDaemon(true);
            return thread;
        });
        worker = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(() -> {
                try { task.run(); }
                finally {
                    try { if (databaseLock != null) databaseLock.close(); }
                    catch (IOException ignored) { }
                    try { if (lockChannel != null) lockChannel.close(); }
                    catch (IOException ignored) { }
                }
            }, "AllayFind-worker");
            thread.setDaemon(true);
            return thread;
        });
        worker.execute(() -> {
            try {
                lockChannel = FileChannel.open(getDataFolder().toPath().resolve("votes.lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                databaseLock = lockChannel.tryLock();
                if (databaseLock == null) throw new IOException("Database already in use");
                try (VoteStorage storage = storage(settings)) {
                    int recovered = storage.recoverInterrupted();
                    storage.snapshotLegacyRewards(settings.commands());
                    if (recovered > 0) getLogger().warning(
                            "Прерванных выдач: " + recovered + ". Проверь /allayfind queue.");
                }
                ready = true;
                rewardStatus = "Работает";
                submitNetwork(() -> schedulePolling(5));
                getLogger().info("AllayFind готов. Проверка локальных наград каждые 5 секунд.");
                getLogger().info("Автоопрос сайта включён: интервал " + settings.pollSeconds()
                        + " сек. Первая проверка через 5 сек.");
            } catch (Exception error) {
                logError("Инициализация базы не выполнена", error);
                onMain(() -> Bukkit.getPluginManager().disablePlugin(this));
            }
        });
        worker.scheduleWithFixedDelay(this::processRewards, 1, 5, TimeUnit.SECONDS);
    }

    @Override public void onDisable() {
        running = false;
        if (network != null) network.shutdownNow();
        if (worker != null) worker.shutdownNow();
        AllayFindApiClient.shutdown();
        // Не ждём фоновый поток здесь: он может ждать основной поток Bukkit.
    }

    private Settings readSettings() {
        String url = getConfig().getString("site-url", "").trim();
        long id = getConfig().getLong("server-id", 0);
        URI uri = URI.create(url);
        boolean localHttp = getConfig().getBoolean("allow-local-http", false);
        String host = uri.getHost();
        boolean local = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (id <= 0 || host == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))
                || !("https".equalsIgnoreCase(uri.getScheme())
                || (localHttp && local && "http".equalsIgnoreCase(uri.getScheme())))) {
            throw new IllegalArgumentException("Invalid site URL or server ID");
        }
        List<String> commands = getConfig().getStringList("reward-commands")
                .stream().map(String::trim).collect(java.util.stream.Collectors.toList());
        if (!validCommands(commands)) throw new IllegalArgumentException("Invalid reward commands");
        commands = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(commands));
        int pollSeconds = getConfig().getInt("poll-seconds", 45);
        if ((getConfig().contains("poll-seconds") && !getConfig().isInt("poll-seconds"))
                || pollSeconds < 15 || pollSeconds > 3600) {
            throw new IllegalArgumentException("poll-seconds must be an integer between 15 and 3600");
        }
        String token = getConfig().getString("api-token", "");
        String scope = AllayFindApiClient.buildEndpoint(url, id, token, localHttp).toString();
        return new Settings(url, id, token, localHttp, scope, commands, pollSeconds);
    }

    private static boolean validCommands(List<String> commands) {
        return !commands.isEmpty() && commands.stream().allMatch(c -> c != null
                && !c.trim().isEmpty() && !c.startsWith("/")
                && c.chars().noneMatch(Character::isISOControl));
    }

    @Override public boolean onCommand(CommandSender sender, Command command,
                                       String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("allayfind")) return false;
        if (!sender.hasPermission("allayfind.admin")) {
            sender.sendMessage("У вас нет прав на эту команду.");
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("status")) {
            sender.sendMessage("—— AllayFind ——");
            sender.sendMessage("ID сервера: " + settings.serverId());
            sender.sendMessage("API-ключ: " + (settings.token().trim().isEmpty() ? "не указан" : "указан"));
            sender.sendMessage("Команд новых наград: " + settings.commands().size());
            sender.sendMessage("Автоопрос настроен: пауза " + settings.pollSeconds() + " сек. между запросами.");
            sender.sendMessage("Награды: проверка каждые 5 сек. Ручной запрос: /allayfind check.");
            sender.sendMessage("Состояния голосов: /allayfind queue");
            sender.sendMessage("База: " + (ready ? "готова" : "не готова") + ". Награды: " + rewardStatus);
            sender.sendMessage("Последний успешный опрос (UTC): "
                    + (lastPollSuccess == null ? "ещё не было" : lastPollSuccess.toString()));
            sender.sendMessage("Последняя ошибка опроса: " + lastPollError);
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            try {
                Settings updated = readSettings();
                if (!settings.scope().equals(updated.scope())) {
                    sender.sendMessage("Сайт или ID изменены. Настройки не применены: нужна отдельная база и перезапуск.");
                    return true;
                }
                settings = updated;
                submitNetwork(() -> schedulePolling(settings.pollSeconds()));
                sender.sendMessage("Настройки обновлены. У сохранённых голосов команды наград остались прежними.");
                sender.sendMessage("Автоопрос: " + updated.pollSeconds() + " сек. Текущий запрос, если есть, завершится со старыми настройками.");
            } catch (RuntimeException error) {
                sender.sendMessage("Ошибка конфигурации. Проверь в том числе poll-seconds: целое число 15–3600. Продолжаю с предыдущими настройками.");
            }
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("check")) {
            checkConnection(sender);
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("queue")) {
            Settings snapshot = settings;
            submit(() -> {
                if (!ready) { reply(sender, "База пока не готова."); return; }
                try (VoteStorage storage = storage(snapshot)) {
                    reply(sender, storage.summary());
                    for (String line : storage.uncertainVotes()) reply(sender, line);
                } catch (Exception error) { report(sender, "Не удалось прочитать очередь", error); }
            });
            return true;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("resolve")) {
            resolve(sender, args[1], args[2]);
            return true;
        }
        sender.sendMessage("/allayfind <status|reload|check|queue>");
        sender.sendMessage("/allayfind resolve <UUID голоса> <completed|pending>");
        return true;
    }

    private void checkConnection(CommandSender sender) {
        if (!checkInProgress.compareAndSet(false, true)) {
            sender.sendMessage("Проверка уже выполняется.");
            return;
        }
        Settings snapshot = settings;
        sender.sendMessage("Получаю голоса с AllayFind и сохраняю в локальную базу...");
        if (!submitNetwork(() -> {
            try { fetchVotes(sender, snapshot); }
            finally { checkInProgress.set(false); }
        })) checkInProgress.set(false);
    }

    // Вызывается только в network. Reload отменяет старое расписание,
    // не прерывая уже начатый HTTP-запрос.
    private void schedulePolling(int initialDelaySeconds) {
        if (automaticPoll != null) automaticPoll.cancel(false);
        if (!running || !ready) return;
        automaticPoll = network.scheduleWithFixedDelay(() -> {
            if (!running || !ready || !checkInProgress.compareAndSet(false, true)) return;
            try { fetchVotes(null, settings); }
            finally { checkInProgress.set(false); }
        }, initialDelaySeconds, settings.pollSeconds(), TimeUnit.SECONDS);
    }

    // sender == null означает автоматический запрос.
    private void fetchVotes(CommandSender sender, Settings snapshot) {
        try {
            if (!running || !ready) {
                if (sender != null) reply(sender, "База пока не готова.");
                return;
            }
            List<VoteRecord> votes = AllayFindApiClient.check(snapshot.siteUrl(),
                    snapshot.serverId(), snapshot.token(), snapshot.allowLocalHttp());
            // Сетевой поток ждёт сохранения, но не занимает поток наград.
            Future<int[]> save = worker.submit(() -> {
                if (!running || !ready) throw new CancellationException();
                try (VoteStorage storage = storage(snapshot)) {
                    return new int[] {storage.saveVotes(votes, snapshot.commands()), storage.countVotes()};
                }
            });
            int[] saved;
            try { saved = save.get(30, TimeUnit.SECONDS); }
            finally { if (!save.isDone()) save.cancel(false); }
            int inserted = saved[0];
            int total = saved[1];
            if (!running) return;
            try {
                if (!votes.isEmpty()) {
                    AllayFindApiClient.acknowledge(snapshot.siteUrl(), snapshot.serverId(),
                            snapshot.token(), snapshot.allowLocalHttp(), votes);
                }
                String message = "Получено: " + votes.size() + ". Новых сохранено: " + inserted
                        + ". Всего в локальной базе: " + total
                        + ". Подтверждено сайту: " + votes.size() + ".";
                if (sender != null) reply(sender, message);
                else if (!votes.isEmpty()) getLogger().info("Автоопрос. " + message);
                lastPollSuccess = java.time.Instant.now();
                lastPollError = "нет";
            } catch (IOException error) {
                pollError(sender, "Голоса сохранены, подтверждение не получено. Автоопрос повторит попытку", error);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            if (running) pollError(sender, "Проверка прервана. Сохранённые голоса остаются в базе", error);
        } catch (Exception error) {
            pollError(sender, "Не удалось получить или сохранить голоса. Автоопрос повторит попытку", error);
        }
    }

    private void pollError(CommandSender sender, String message, Exception error) {
        lastPollError = errorLabel(error);
        if (sender != null) report(sender, message, error);
        else logError(message, error);
    }

    private void processRewards() {
        if (!running || !ready || rewardsPaused) return;
        try {
            List<OnlinePlayer> online = callMain(() -> Bukkit.getOnlinePlayers().stream()
                    .map(p -> new OnlinePlayer(p.getUniqueId(), p.getName())).collect(java.util.stream.Collectors.toList()));
            rewardStatus = "Работает";
            try (VoteStorage storage = storage(settings)) {
                // Ограничиваем выдачу за один проход, чтобы не создавать всплеск команд.
                int budget = 50;
                for (OnlinePlayer player : online) {
                    if (!player.name().matches("[A-Za-z0-9_.]{1,32}")) continue;
                    for (VoteStorage.Reward reward : storage.pendingFor(player.name())) {
                        if (!running || budget-- <= 0) return;
                        if (!storage.transition(reward.id(), "pending", "processing")) continue;
                        String state;
                        try {
                            state = callMain(() -> executeReward(reward, player));
                        } catch (InterruptedException error) {
                            // processing станет uncertain при следующем запуске.
                            Thread.currentThread().interrupt();
                            return;
                        } catch (Exception error) {
                            state = "uncertain";
                            // Не ждём основной поток заново для каждого голоса при лаге.
                            budget = 0;
                        }
                        if (!storage.transition(reward.id(), "processing", state)) {
                            throw new IllegalStateException("Reward state changed unexpectedly");
                        }
                        if ("uncertain".equals(state)) {
                            getLogger().warning("Нужна проверка награды " + reward.id()
                                    + " для " + reward.nickname() + ". /allayfind queue");
                        } else if ("completed".equals(state)) {
                            getLogger().info("Команды награды выполнены: " + reward.id()
                                    + " для " + player.name());
                        }
                    }
                }
            }
        } catch (TimeoutException error) {
            // Игроки ещё не получены, голоса не захвачены: просто повторим позже.
            rewardStatus = "Основной поток задержан; повторная проверка через 5 сек.";
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            // Если запись результата в SQLite не удалась, прекращаем выдачу до перезапуска.
            rewardsPaused = true;
            rewardStatus = "Остановлено: " + errorLabel(error) + ". Нужен перезапуск после исправления.";
            logError("Выдача остановлена. Устрани ошибку и перезапусти сервер", error);
        }
    }

    // Только основной поток сервера. Возвращает результат попытки выдачи.
    private String executeReward(VoteStorage.Reward reward, OnlinePlayer identity) {
        if (!running) return "pending";
        Player player = Bukkit.getPlayer(identity.id());
        if (player == null || !player.isOnline()
                || !player.getName().equalsIgnoreCase(reward.nickname())) return "pending";
        return runCommands(reward, player.getName(), player.getUniqueId(),
                command -> running && Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command));
    }

    static String runCommands(VoteStorage.Reward reward, String name, UUID uuid, Predicate<String> dispatch) {
        if (!name.matches("[A-Za-z0-9_.]{1,32}") || !validCommands(reward.commands())) return "uncertain";
        try {
            for (String template : reward.commands()) {
                String command = template.replace("{player}", name)
                        .replace("{uuid}", uuid.toString())
                        .replace("{vote_id}", reward.id());
                if (!dispatch.test(command)) return "uncertain";
            }
            return "completed";
        } catch (RuntimeException error) {
            return "uncertain";
        }
    }

    private void resolve(CommandSender sender, String rawId, String state) {
        String id;
        try { id = UUID.fromString(rawId).toString(); }
        catch (IllegalArgumentException error) { sender.sendMessage("Некорректный UUID голоса."); return; }
        if (!java.util.Arrays.asList("pending", "completed").contains(state)) {
            sender.sendMessage("Выбери completed или pending.");
            return;
        }
        Settings snapshot = settings;
        submit(() -> {
            if (!ready) { reply(sender, "База пока не готова."); return; }
            try (VoteStorage storage = storage(snapshot)) {
                boolean changed = storage.transition(id, "uncertain", state);
                reply(sender, changed ? "Голос " + id + ": " + state
                        : "Голос не найден или его состояние не uncertain.");
                if (changed) getLogger().info("Ручное решение для " + id + ": " + state);
            } catch (Exception error) { report(sender, "Не удалось изменить состояние", error); }
        });
    }

    private VoteStorage storage(Settings s) throws java.sql.SQLException {
        return new VoteStorage(databaseFile, s.scope());
    }

    private <T> T callMain(Callable<T> action) throws Exception {
        if (!running) throw new InterruptedException("Plugin stopping");
        Future<T> task = mainThread.call(() -> {
            if (!running) throw new CancellationException();
            return action.call();
        });
        try { return task.get(10, TimeUnit.SECONDS); }
        finally { if (!task.isDone()) task.cancel(false); }
    }

    private boolean submit(Runnable action) {
        if (!running) return false;
        try { worker.execute(action); return true; }
        catch (RejectedExecutionException ignored) { return false; }
    }

    private boolean submitNetwork(Runnable action) {
        if (!running) return false;
        try { network.execute(action); return true; }
        catch (RejectedExecutionException ignored) { return false; }
    }

    private void onMain(Runnable action) {
        if (!running) return;
        try {
            mainThread.run(() -> { if (running) action.run(); });
        } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { }
    }

    private void reply(CommandSender sender, String message) {
        onMain(() -> sender.sendMessage(message));
    }

    private void report(CommandSender sender, String message, Exception error) {
        reply(sender, message + ". Ошибка: " + errorLabel(error));
        logError(message, error);
    }

    private void logError(String message, Exception error) {
        getLogger().warning(message + ". Ошибка: " + errorLabel(error));
        // Не печатаем API-ключи и произвольное содержимое HTTP-ответов.
    }

    private static String errorLabel(Throwable error) {
        if (error instanceof ExecutionException && error.getCause() != null) error = error.getCause();
        if (error instanceof AllayFindApiClient.HttpStatusException) {
            return "HTTP " + ((AllayFindApiClient.HttpStatusException) error).status();
        }
        if (error instanceof java.sql.SQLException) {
            return "SQLite (код " + ((java.sql.SQLException) error).getErrorCode() + ")";
        }
        return error.getClass().getSimpleName();
    }
}
