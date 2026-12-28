package net.allayfind;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

public final class AllayFindApiClient {
    private static final int MAX_BODY = 262144;
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "AllayFind-http-deadline");
        thread.setDaemon(true);
        return thread;
    });
    static { DEADLINES.setRemoveOnCancelPolicy(true); }
    private AllayFindApiClient() {}

    public static final class HttpStatusException extends IOException {
        private final int status;
        HttpStatusException(int status) { super("HTTP " + status); this.status = status; }
        public int status() { return status; }
    }

    public static URI buildEndpoint(String siteUrl, long serverId, String token, boolean allowLocalHttp) {
        if (serverId <= 0) throw new IllegalArgumentException("Укажи положительный server-id.");
        if (token == null || !token.matches("[A-Za-z0-9_-]{20,128}")) {
            throw new IllegalArgumentException("Укажи API-ключ AllayFind.");
        }
        URI origin;
        try { origin = URI.create(siteUrl.trim()); }
        catch (RuntimeException error) { throw new IllegalArgumentException("Некорректный site-url."); }
        String host = origin.getHost();
        boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        if (host == null || origin.getUserInfo() != null || origin.getQuery() != null
                || origin.getFragment() != null
                || !(origin.getPath().isEmpty() || "/".equals(origin.getPath()))
                || !("https".equalsIgnoreCase(origin.getScheme())
                || (allowLocalHttp && local && "http".equalsIgnoreCase(origin.getScheme())))) {
            throw new IllegalArgumentException("Нужен HTTPS-адрес сайта без пути. HTTP разрешён только локально.");
        }
        return origin.resolve("/api/v1/servers/" + serverId + "/votes/");
    }

    public static List<VoteRecord> check(String siteUrl, long serverId, String token,
                                         boolean allowLocalHttp) throws IOException, InterruptedException {
        String body = request(buildEndpoint(siteUrl, serverId, token, allowLocalHttp), token, null);
        try {
            JsonArray rows = JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("votes");
            if (rows == null || rows.size() > 100) throw new IllegalArgumentException();
            List<VoteRecord> votes = new ArrayList<>();
            Set<UUID> seen = new HashSet<>();
            for (JsonElement element : rows) {
                JsonObject row = element.getAsJsonObject();
                if (row.get("server_id").getAsBigDecimal().longValueExact() != serverId) throw new IllegalArgumentException();
                String rawId = string(row, "id");
                UUID id = UUID.fromString(rawId);
                if (!id.toString().equalsIgnoreCase(rawId) || !seen.add(id)) throw new IllegalArgumentException();
                String nickname = string(row, "nickname");
                String edition = string(row, "edition");
                if (!nickname.matches("[A-Za-z0-9_.][A-Za-z0-9_. ]{0,31}")
                        || !("java".equals(edition) || "bedrock".equals(edition))) throw new IllegalArgumentException();
                votes.add(new VoteRecord(id, nickname, edition, Instant.parse(string(row, "created_at"))));
            }
            return Collections.unmodifiableList(votes);
        } catch (RuntimeException error) {
            throw new IOException("Некорректные данные голосов.");
        }
    }

    private static String string(JsonObject row, String key) {
        JsonPrimitive value = row.getAsJsonPrimitive(key);
        if (value == null || !value.isString()) throw new IllegalArgumentException();
        return value.getAsString();
    }

    public static void acknowledge(String siteUrl, long serverId, String token,
                                   boolean allowLocalHttp, List<VoteRecord> votes)
            throws IOException, InterruptedException {
        if (votes.isEmpty()) return;
        if (votes.size() > 100) throw new IllegalArgumentException("Не более 100 голосов за запрос.");
        JsonArray ids = new JsonArray();
        for (VoteRecord vote : votes) ids.add(vote.id().toString());
        JsonObject payload = new JsonObject();
        payload.add("ids", ids);
        String body = request(buildEndpoint(siteUrl, serverId, token, allowLocalHttp), token, payload.toString());
        try {
            if (!"ok".equals(string(JsonParser.parseString(body).getAsJsonObject(), "status"))) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException error) { throw new IOException("Некорректное подтверждение сайта."); }
    }

    private static String request(URI endpoint, String token, String payload)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        final HttpURLConnection connection = (HttpURLConnection) endpoint.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(15000);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestMethod(payload == null ? "GET" : "POST");
        ScheduledFuture<?> deadline = DEADLINES.schedule(connection::disconnect, 20, TimeUnit.SECONDS);
        long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            if (payload != null) {
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
            }
            int status = connection.getResponseCode();
            if (status != 200) throw new HttpStatusException(status);
            if (connection.getContentLengthLong() > MAX_BODY) throw new IOException("Ответ сайта слишком большой.");
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    if (System.nanoTime() > expires) throw new SocketTimeoutException("HTTP deadline");
                    if (output.size() + length > MAX_BODY) throw new IOException("Ответ сайта слишком большой.");
                    output.write(buffer, 0, length);
                }
                if (System.nanoTime() > expires) throw new SocketTimeoutException("HTTP deadline");
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            deadline.cancel(false);
            connection.disconnect();
        }
    }

    public static void shutdown() { DEADLINES.shutdownNow(); }
}
