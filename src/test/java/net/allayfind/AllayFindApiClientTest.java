package net.allayfind;

import com.sun.net.httpserver.HttpServer;
import org.junit.*;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;

import static org.junit.Assert.*;

public class AllayFindApiClientTest {
    private static final String TOKEN = "test_api_token_with_enough_entropy";
    private final String id = UUID.randomUUID().toString();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private final AtomicReference<String> acknowledged = new AtomicReference<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger trapped = new AtomicInteger();
    private volatile String response = "{\"votes\":[{\"id\":\"" + id + "\",\"server_id\":7,\"nickname\":\"Player_1\","
            + "\"edition\":\"java\",\"created_at\":\"2026-09-11T00:00:00Z\"}]}";
    private HttpServer server;
    private String origin;

    @Before public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/trap", exchange -> { trapped.incrementAndGet(); exchange.close(); });
        server.createContext("/api/v1/servers/7/votes/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String text = response;
            if (exchange.getRequestMethod().equals("POST")) {
                acknowledged.set(new BufferedReader(new InputStreamReader(
                        exchange.getRequestBody(), StandardCharsets.UTF_8)).readLine());
                text = "{\"status\":\"ok\"}";
            }
            if (status.get() == 302) exchange.getResponseHeaders().add("Location", origin + "/trap");
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @After public void stop() { server.stop(0); }

    private List<VoteRecord> check() throws Exception {
        return AllayFindApiClient.check(origin, 7, TOKEN, true);
    }

    private String failure() throws Exception {
        try { check(); }
        catch (IOException error) { return error.toString(); }
        throw new AssertionError("Response must be rejected");
    }

    @Test public void receivesAndAcknowledgesVotes() throws Exception {
        List<VoteRecord> votes = check();
        assertEquals("Bearer " + TOKEN, authorization.get());
        assertEquals("Player_1", votes.get(0).nickname());
        assertNull(acknowledged.get());
        AllayFindApiClient.acknowledge(origin, 7, TOKEN, true, votes);
        assertTrue(acknowledged.get().contains(id));
    }

    @Test public void rejectsWrongServerCommandInjectionAndHugeResponse() throws Exception {
        String valid = response;
        response = valid.replace("\"server_id\":7", "\"server_id\":8");
        failure();
        response = valid.replace("Player_1", "Player;op");
        failure();
        response = new String(new char[300000]).replace('\0', 'x');
        failure();
    }

    @Test public void redirectAndUnauthorizedAreNotAccepted() throws Exception {
        status.set(302);
        failure();
        assertEquals("Token must not follow a redirect", 0, trapped.get());
        status.set(401);
        String error = failure();
        assertTrue(error.contains("401"));
        assertFalse(error.contains(TOKEN));
    }

    @Test public void requiresHttpsOriginWithoutCredentials() {
        AllayFindApiClient.buildEndpoint("https://allayfind.com", 7, TOKEN, false);
        for (String url : Arrays.asList("http://example.com", "https://user:pass@example.com", "https://example.com/path")) {
            try { AllayFindApiClient.buildEndpoint(url, 7, TOKEN, true); }
            catch (IllegalArgumentException expected) { continue; }
            fail(url);
        }
        try { AllayFindApiClient.buildEndpoint(origin, 7, TOKEN, false); }
        catch (IllegalArgumentException expected) { return; }
        fail("HTTP must be off by default");
    }
}
