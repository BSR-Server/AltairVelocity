package org.bsrserver.altair.velocity.data;

import com.sun.net.httpserver.HttpServer;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import org.bsrserver.altair.velocity.AltairVelocity;
import org.bsrserver.altair.velocity.whitelist.WhitelistEventHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class DataManagerTest {
    private static final UUID ALICE = new UUID(0, 1);
    private static final UUID BANNED = new UUID(0, 2);
    private static final UUID INACTIVE = new UUID(0, 3);
    private static final UUID DELETING = new UUID(0, 4);
    private static final UUID BOB = new UUID(0, 5);
    private static final UUID UNBOUND = new UUID(0, 6);
    private static final String OLD = "fixture-old";
    private static final String OTHER = "fixture-other";
    private static final String GROUPS = "/api/v1/minecraft/serverGroups?withServers=true&withAccounts=true";
    private static final String ACCOUNTS = "/api/v1/auth/accounts";
    private static final String SERVERS = "/api/v1/minecraft/servers";

    @TempDir Path directory;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private HttpServer api;
    private String baseUrl;
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private volatile CountDownLatch groupsRequested;
    private volatile CountDownLatch releaseGroups;

    record Reply(int status, String body) {}

    @BeforeEach void startApi() throws IOException {
        revision(false);
        api = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + api.getAddress().getPort() + "/api";
        api.setExecutor(executor);
        api.createContext("/", exchange -> {
            try (exchange) {
                String route = exchange.getRequestURI().toString();
                Reply reply = replies.get(route);
                CountDownLatch arrived = groupsRequested;
                CountDownLatch release = releaseGroups;
                if (route.equals(GROUPS) && arrived != null) {
                    arrived.countDown();
                    try {
                        if (!release.await(15, TimeUnit.SECONDS)) return;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (reply == null || !"GET".equals(exchange.getRequestMethod()) ||
                        !"KeySecuredClient fixture-only".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    reply = new Reply(400, "{}");
                }
                byte[] body = reply.body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(reply.status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        api.start();
    }

    @AfterEach void close() {
        if (releaseGroups != null) releaseGroups.countDown();
        stopApi();
        executor.shutdownNow();
    }

    private void stopApi() {
        if (api != null) {
            api.stop(0);
            api = null;
        }
    }

    private AltairVelocity boot() throws Exception {
        Files.writeString(directory.resolve("config.toml"), "[backend]\nbaseurl=\"" + baseUrl +
                "\"\nsecuredClientKey=\"fixture-only\"\n");
        Files.writeString(directory.resolve("defaultCredentials.json"), "{}\n");
        var plugin = new AltairVelocity(null, LoggerFactory.getLogger(DataManagerTest.class), directory);
        // Barrier behind the immediate startup refresh; no test ever waits for the minute poll.
        try {
            plugin.getScheduledExecutorService().submit(() -> {}).get(20, TimeUnit.SECONDS);
        } finally {
            plugin.getScheduledExecutorService().shutdownNow();
            assertTrue(plugin.getScheduledExecutorService().awaitTermination(5, TimeUnit.SECONDS));
        }
        return plugin;
    }

    private void revision(boolean second) {
        put(ACCOUNTS, "accounts", "[" + account(1, false, true) + "," + account(2, true, true) + "," +
                account(3, false, false) + "," + account(4, false, true) + "," + account(5, false, true) + "]");
        put("/api/v1/minecraft/minecraftProfiles?getAll=true", "minecraftProfiles", "[" + profile(1, second ? 5 : 1) +
                "," + profile(2, 2) + "," + profile(3, 3) + "," + profile(4, 4) + "," + profile(5, second ? 1 : 5) + "]");
        put(SERVERS, "servers", "[" + server(10, OLD) + "," + server(20, OTHER) + "]");
        groupRows(group(10, "[]", second ? "[20]" : "[10]", "[]"), group(11, "[10]", "[]", "[1,2,3,4]"));
        put("/api/v1/hitokoto/quotations", "quotations", "[{\"sourceName\":\"Fixture\",\"content\":\"" +
                (second ? "new" : "old") + "\"}]");
    }

    private void groupRows(String... rows) {
        put(GROUPS, "serverGroups", "[" + String.join(",", rows) + "]");
    }

    private void put(String path, String key, String array) {
        replies.put(path, new Reply(200, "{\"status\":\"success\",\"data\":{\"" + key + "\":" + array + "}}"));
    }

    private static String account(int id, boolean banned, boolean active) {
        return "{\"accountId\":" + id + ",\"username\":\"fixture\",\"role\":\"ROLE_MEMBER\",\"isBanned\":" + banned +
                ",\"isActive\":" + active + "}";
    }

    private static String profile(int uuid, int account) {
        return "{\"uuid\":\"" + new UUID(0, uuid) + "\",\"accountId\":" + account +
                (uuid == 4 ? ",\"scheduledDeletionAt\":\"2027-01-01T00:00:00Z\"" : "") + "}";
    }

    private static String server(int id, String name) {
        return "{\"serverId\":" + id + ",\"serverName\":\"" + name + "\",\"givenName\":\"Fixture\",\"foundationDate\":\"2024-01-01\",\"priority\":0}";
    }

    private static String group(int id, String parents, String servers, String accounts) {
        return "{\"groupId\":" + id + ",\"name\":\"fixture-group-" + id + "\",\"parents\":" + parents +
                ",\"servers\":" + servers + ",\"accounts\":" + accounts + "}";
    }

    private byte[] saved() throws IOException {
        return Files.readAllBytes(directory.resolve("dataCache-v2.dat"));
    }

    @Test void repeatedSuccessfulRefreshKeepsIdenticalPermissionsAndCache() throws Exception {
        var manager = boot().getDataManager();
        byte[] initial = saved();
        for (int i = 0; i < 4; i++) {
            assertTrue(manager.updateData());
            assertTrue(manager.isWhitelisted(ALICE, OLD));
            assertFalse(manager.isWhitelisted(ALICE, OTHER));
            assertArrayEquals(initial, saved());
        }
    }

    @Test void connectionRefusedDoesNotGrowOrRewriteTheLastGoodCache() throws Exception {
        var manager = boot().getDataManager();
        byte[] initial = saved();
        stopApi();
        for (int i = 0; i < 3; i++) {
            assertFalse(manager.updateData());
            assertTrue(manager.isWhitelisted(ALICE, OLD));
        }
        assertArrayEquals(initial, saved(), "outages must not append or persist derived lists");
    }

    @Test void partialFailureNeverPublishesMixedPermissionsAndRecoveryPublishesNewRevision() throws Exception {
        var manager = boot().getDataManager();
        byte[] initial = saved();
        revision(true);
        Reply validGroups = replies.get(GROUPS);
        replies.put(GROUPS, new Reply(503, validGroups.body)); // even a plausible JSON body is not a success
        assertFalse(manager.updateData());
        assertTrue(manager.isWhitelisted(ALICE, OLD), "the former binding and groups must remain in use");
        assertFalse(manager.isWhitelisted(BOB, OTHER));
        assertEquals("Fixture：old", manager.getRandomQuotation());
        assertArrayEquals(initial, saved());

        replies.put(GROUPS, validGroups);
        assertTrue(manager.updateData());
        assertFalse(manager.isWhitelisted(ALICE, OLD));
        assertFalse(manager.isWhitelisted(BOB, OLD));
        assertTrue(manager.isWhitelisted(BOB, OTHER));
        assertEquals("Fixture：new", manager.getRandomQuotation());
    }

    @Test void readsKeepUsingTheOldSnapshotDuringRefresh() throws Exception {
        var manager = boot().getDataManager();
        revision(true);
        releaseGroups = new CountDownLatch(1);
        groupsRequested = new CountDownLatch(1);
        var refresh = executor.submit(() -> { manager.updateData(); });
        try {
            assertTrue(groupsRequested.await(10, TimeUnit.SECONDS));
            var read = executor.submit(() -> manager.isWhitelisted(ALICE, OLD) && !manager.isWhitelisted(BOB, OTHER));
            assertTrue(read.get(2, TimeUnit.SECONDS), "readers must not see in-flight changes or wait for HTTP");
        } finally {
            releaseGroups.countDown();
        }
        refresh.get(10, TimeUnit.SECONDS);
        assertTrue(manager.isWhitelisted(BOB, OTHER));
        assertFalse(manager.isWhitelisted(ALICE, OLD));
    }

    @Test void invalidShapeAndDanglingReferencesDoNotReplaceGoodSnapshot() throws Exception {
        var manager = boot().getDataManager();
        byte[] initial = saved();
        for (String bad : new String[]{"{}", "{\"status\":\"success\",\"data\":{\"serverGroups\":{}}}",
                "{\"status\":\"success\",\"data\":{\"serverGroups\":[" + group(11, "[999]", "[]", "[1]") + "]}}"}) {
            replies.put(GROUPS, new Reply(200, bad));
            assertFalse(manager.updateData());
            assertTrue(manager.isWhitelisted(ALICE, OLD));
            assertArrayEquals(initial, saved());
        }
    }

    @Test void rejectsPartialHttpStatusAndNonSuccessEnvelopeDespiteValidRows() throws Exception {
        var manager = boot().getDataManager();
        byte[] initial = saved();
        revision(true);
        String valid = replies.get(GROUPS).body;
        for (Reply bad : new Reply[]{new Reply(206, valid), new Reply(200, valid.replace("success", "error"))}) {
            replies.put(GROUPS, bad);
            assertFalse(manager.updateData());
            assertTrue(manager.isWhitelisted(ALICE, OLD));
            assertArrayEquals(initial, saved());
        }
    }

    @Test void nullableDisplayFieldsDoNotBlockPermissionRevocation() throws Exception {
        var manager = boot().getDataManager();
        revision(true);
        put(SERVERS, "servers", "[" + server(10, OLD).replace("\"Fixture\"", "null") + "," + server(20, OTHER) + "]");
        put("/api/v1/hitokoto/quotations", "quotations", "[{\"sourceName\":null,\"content\":\"Fixture quote\"}]");
        assertTrue(manager.updateData());
        assertFalse(manager.isWhitelisted(ALICE, OLD));
        assertTrue(manager.isWhitelisted(BOB, OTHER));
    }

    @Test void failedAtomicWriteDoesNotPublishUndurablePermissions() throws Exception {
        var manager = boot().getDataManager();
        Path cache = directory.resolve("dataCache-v2.dat");
        Path previous = Files.move(cache, cache.resolveSibling("backed-up-fixture.dat"));
        Files.createDirectory(cache);
        Files.createFile(cache.resolve("nonempty"));
        revision(true);
        try {
            assertFalse(manager.updateData());
            assertTrue(manager.isWhitelisted(ALICE, OLD));
            assertFalse(manager.isWhitelisted(BOB, OTHER));
        } finally {
            Files.delete(cache.resolve("nonempty"));
            Files.delete(cache);
            Files.move(previous, cache);
        }
        stopApi();
        assertTrue(boot().getDataManager().isWhitelisted(ALICE, OLD));
    }

    @Test void diamondAndCycleResolveUsingRawIdsWithoutGrantingUnrelatedServer() throws Exception {
        groupRows(group(10, "[]", "[10,10]", "[]"), group(11, "[10]", "[]", "[]"),
                group(12, "[10,13]", "[]", "[]"), group(13, "[11,12,12]", "[]", "[1]"),
                group(13, "[12,11]", "[]", "[1,1]"), group(14, "[14]", "[20]", "[]"));
        put(SERVERS, "servers", "[" + server(10, OLD) + "," + server(10, OLD) + "," + server(20, OTHER) + "]");
        var manager = boot().getDataManager();
        assertTrue(manager.isWhitelisted(ALICE, OLD));
        assertFalse(manager.isWhitelisted(ALICE, OTHER));
        assertFalse(manager.isWhitelisted(BOB, OLD));
        assertTrue(manager.getDebugInfo().contains("servers=2, groups=5"));
    }

    @Test void offlineRestartLoadsCurrentCacheAndRetainsLoginSemantics() throws Exception {
        boot();
        byte[] original = saved();
        stopApi();
        var first = boot();
        var manager = first.getDataManager();
        assertTrue(manager.isWhitelisted(ALICE, OLD));
        assertFalse(manager.isWhitelisted(ALICE, OTHER));
        assertEquals("Fixture：old", manager.getRandomQuotation());
        assertArrayEquals(original, saved());
        assertLogin(first, ALICE, true);
        assertLogin(first, BANNED, false);
        assertLogin(first, INACTIVE, false);
        assertLogin(first, DELETING, false);
        assertLogin(first, UNBOUND, false);
        assertPreConnect(first, ALICE, OLD, true);
        assertPreConnect(first, ALICE, OTHER, false);
        assertPreConnect(first, UNBOUND, OLD, false);
    }

    @Test void offlineWithoutValidCacheFailsClosed() throws Exception {
        stopApi();
        var plugin = boot();
        assertLogin(plugin, ALICE, false);
        assertPreConnect(plugin, ALICE, OLD, false);
    }

    @Test void corruptV2FailsClosed() throws Exception {
        stopApi();
        Path current = directory.resolve("dataCache-v2.dat");
        Files.writeString(current, "not a cache");
        var plugin = boot();
        assertLogin(plugin, ALICE, false);
        assertPreConnect(plugin, ALICE, OLD, false);
        assertEquals("not a cache", Files.readString(current));
    }

    @Test void offlineStartupIgnoresOldCachePathEvenWhenItsBytesAreReadable() throws Exception {
        boot();
        byte[] original = saved();
        stopApi();
        Path current = directory.resolve("dataCache-v2.dat");
        Path old = Files.move(current, directory.resolve("dataCache.dat"));
        var plugin = boot();
        assertLogin(plugin, ALICE, false);
        assertPreConnect(plugin, ALICE, OLD, false);
        assertTrue(Files.notExists(current));
        assertArrayEquals(original, Files.readAllBytes(old));
    }

    @Test void deniedTransferNotifiesAlreadyConnectedPlayerWithoutDisconnecting() throws Exception {
        var plugin = boot();
        var messages = new java.util.ArrayList<String>();
        var current = (ServerConnection) Proxy.newProxyInstance(ServerConnection.class.getClassLoader(),
                new Class<?>[]{ServerConnection.class}, (p, method, args) -> {
                    if (method.getName().equals("getServer")) return target(OLD);
                    throw new AssertionError(method);
                });
        var connected = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                new Class<?>[]{Player.class}, (p, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> ALICE;
                    case "getCurrentServer" -> Optional.of(current);
                    case "sendMessage" -> { messages.add(method.getName()); yield null; }
                    default -> throw new AssertionError(method);
                });
        var event = new ServerPreConnectEvent(connected, target(OTHER));
        new WhitelistEventHandler().onServerPreConnectedEvent(plugin, event);
        assertFalse(event.getResult().isAllowed());
        assertEquals(1, messages.size());
    }

    private static void assertLogin(AltairVelocity plugin, UUID id, boolean allowed) {
        var event = new LoginEvent(player(id));
        new WhitelistEventHandler().onLoginEvent(plugin, event);
        assertEquals(allowed, event.getResult().isAllowed());
    }

    private static void assertPreConnect(AltairVelocity plugin, UUID id, String name, boolean allowed) {
        var event = new ServerPreConnectEvent(player(id), target(name));
        new WhitelistEventHandler().onServerPreConnectedEvent(plugin, event);
        assertEquals(allowed, event.getResult().isAllowed());
    }

    private static RegisteredServer target(String name) {
        return (RegisteredServer) Proxy.newProxyInstance(RegisteredServer.class.getClassLoader(),
                new Class<?>[]{RegisteredServer.class}, (p, method, args) -> {
                    if (method.getName().equals("getServerInfo")) return new com.velocitypowered.api.proxy.server.ServerInfo(name,
                            new InetSocketAddress("127.0.0.1", 25566));
                    throw new AssertionError(method);
                });
    }

    private static Player player(UUID id) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getCurrentServer" -> Optional.empty();
                    case "disconnect" -> null;
                    default -> throw new AssertionError(method);
                });
    }
}
