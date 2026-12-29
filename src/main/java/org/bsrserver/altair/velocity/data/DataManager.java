package org.bsrserver.altair.velocity.data;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.bsrserver.altair.velocity.AltairVelocity;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

public class DataManager {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private final OkHttpClient client = new OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build();
    private final AltairVelocity altairVelocity;
    private final Logger logger;
    private final Path cacheFile;
    private volatile CacheSnapshot current;

    public DataManager(AltairVelocity altairVelocity) {
        this.altairVelocity = altairVelocity;
        this.logger = altairVelocity.getLogger();
        Path directory = altairVelocity.getDataDirectory().toAbsolutePath();
        this.cacheFile = directory.resolve(CacheFiles.CURRENT_NAME);
        loadCache();
        altairVelocity.getScheduledExecutorService().scheduleWithFixedDelay(this::updateData, 0, 60, TimeUnit.SECONDS);
    }

    private void loadCache() {
        if (Files.notExists(cacheFile, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            current = CacheFiles.read(cacheFile);
            logger.info("Loaded Altair cache v2");
        } catch (IOException | ClassNotFoundException | RuntimeException e) {
            logger.warn("Rejected {} ({}); no valid permission snapshot until a complete refresh",
                    cacheFile.getFileName(), e.getClass().getSimpleName());
        }
    }

    private <T> List<T> fetch(String path, String field, Function<JSONObject, T> parse) throws IOException {
        var config = altairVelocity.getConfig();
        try {
            Request request = new Request.Builder().url(config.getBackendBaseUrl() + path)
                    .header("Authorization", "KeySecuredClient " + config.getBackendSecuredClientKey()).build();
            try (Response response = client.newCall(request).execute()) {
                if (response.code() != 200) throw new InvalidResponse(field + " HTTP " + response.code());
                if (response.body() == null) throw new InvalidResponse(field + " has no response body");
                byte[] bytes = response.body().byteStream().readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) throw new InvalidResponse(field + " response too large");
                JSONObject root = JSONObject.parseObject(new String(bytes, StandardCharsets.UTF_8));
                if (root == null || !"success".equals(root.get("status")) || !(root.get("data") instanceof JSONObject data)
                        || !(data.get(field) instanceof JSONArray array)) throw new InvalidResponse(field + " invalid success envelope or missing data array");
                var rows = new ArrayList<T>(array.size());
                for (Object row : array) {
                    if (!(row instanceof JSONObject object)) throw new InvalidResponse(field + " contains a non-object record");
                    rows.add(parse.apply(object));
                }
                return rows;
            }
        } catch (InvalidResponse e) {
            throw e;
        } catch (RuntimeException e) {
            // Do not log remote response bodies, URL parameters or credentials from parsing exceptions.
            throw new IOException(field + " malformed response or configuration (" + e.getClass().getSimpleName() + ")");
        } catch (IOException e) {
            // Transport errors may contain the remote URL.
            throw new IOException(field + " request failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static final class InvalidResponse extends IOException {
        InvalidResponse(String message) {
            super(message);
        }
    }

    /** Serializes writers only. Readers always use one already-published snapshot without taking this lock. */
    public synchronized boolean updateData() {
        CacheSnapshot next;
        try {
            var accounts = index(fetch("/v1/auth/accounts", "accounts", DataManager::parseAccount), Account::getAccountId);
            var quotes = fetch("/v1/hitokoto/quotations", "quotations",
                    row -> optionalString(row, "sourceName") + "：" + string(row, "content"));
            var profiles = index(fetch("/v1/minecraft/minecraftProfiles?getAll=true", "minecraftProfiles",
                    DataManager::parseProfile), MinecraftProfile::getUuid);
            var servers = index(fetch("/v1/minecraft/servers", "servers", DataManager::parseServer), ServerInfo::getServerName);
            var groups = fetch("/v1/minecraft/serverGroups?withServers=true&withAccounts=true", "serverGroups", DataManager::parseGroup);
            next = new CacheSnapshot(Cache.builder().accountHashMap(accounts).quotations(quotes)
                    .minecraftProfileHashMap(profiles).serverInfoHashMap(servers).serverGroups(groups).build());
        } catch (IOException e) {
            logger.warn("Altair refresh rejected: {}; {}", e.getMessage(), fallbackStatus());
            return false;
        } catch (RuntimeException e) {
            // Cache validation errors are intentionally not rendered with row data.
            logger.warn("Altair refresh rejected: inconsistent snapshot ({}); {}", e.getClass().getSimpleName(), fallbackStatus());
            return false;
        }
        try {
            CacheFiles.write(cacheFile, next);
        } catch (IOException | RuntimeException e) {
            logger.warn("Altair refresh rejected: cache v2 write failed ({}); {}", e.getClass().getSimpleName(), fallbackStatus());
            return false;
        }
        current = next;
        return true;
    }

    private String fallbackStatus() {
        return current == null ? "no valid permission snapshot" : "retaining previous complete snapshot";
    }

    private static <K, T> HashMap<K, T> index(List<T> rows, Function<T, K> key) {
        var result = new HashMap<K, T>();
        for (T row : rows) {
            T previous = result.putIfAbsent(key.apply(row), row);
            if (previous != null && !previous.equals(row)) throw new IllegalArgumentException("conflicting record key");
        }
        return result;
    }

    private static Account parseAccount(JSONObject row) {
        var account = new Account();
        account.setAccountId(integer(row.get("accountId")));
        account.setUsername(string(row, "username"));
        account.setRole(Role.valueOf(string(row, "role")));
        account.setIsBanned(bool(row, "isBanned"));
        account.setIsActive(bool(row, "isActive"));
        return account;
    }

    private static MinecraftProfile parseProfile(JSONObject row) {
        var profile = new MinecraftProfile();
        profile.setUuid(UUID.fromString(string(row, "uuid")));
        profile.setAccountId(integer(row.get("accountId")));
        if (row.get("scheduledDeletionAt") != null) profile.setScheduledDeletionAt(Instant.parse(string(row, "scheduledDeletionAt")));
        return profile;
    }

    private static ServerInfo parseServer(JSONObject row) {
        return new ServerInfo(integer(row.get("serverId")), string(row, "serverName"), optionalString(row, "givenName"),
                LocalDate.parse(string(row, "foundationDate")), integer(row.get("priority")));
    }

    private static ServerGroup parseGroup(JSONObject row) {
        var group = new ServerGroup();
        group.setGroupId(integer(row.get("groupId")));
        group.setName(string(row, "name"));
        group.setParents(ids(row, "parents"));
        group.setServers(ids(row, "servers"));
        group.setAccounts(ids(row, "accounts"));
        return group;
    }

    private static List<Integer> ids(JSONObject row, String field) {
        if (!(row.get(field) instanceof JSONArray array)) throw new IllegalArgumentException(field + " is not an array");
        var ids = new ArrayList<Integer>(array.size());
        for (Object value : array) ids.add(integer(value));
        return ids;
    }

    private static int integer(Object value) {
        if (value instanceof Integer n) return n;
        if (value instanceof Long n) return Math.toIntExact(n);
        throw new IllegalArgumentException("expected an integer");
    }

    private static String string(JSONObject row, String field) {
        if (row.get(field) instanceof String value) return value;
        throw new IllegalArgumentException("expected a string");
    }

    private static String optionalString(JSONObject row, String field) {
        return row.get(field) == null ? null : string(row, field);
    }

    private static boolean bool(JSONObject row, String field) {
        if (row.get(field) instanceof Boolean value) return value;
        throw new IllegalArgumentException("expected a boolean");
    }

    public String getDebugInfo() {
        CacheSnapshot snapshot = current;
        return snapshot == null ? "No valid permission snapshot" : snapshot.summary();
    }

    public Optional<ServerInfo> getServerInfo(String serverName) {
        CacheSnapshot snapshot = current;
        return snapshot == null ? Optional.empty() : snapshot.getServerInfo(serverName);
    }

    public String getRandomQuotation() {
        CacheSnapshot snapshot = current;
        return snapshot == null ? "" : snapshot.randomQuotation();
    }

    public Optional<Account> getAccount(UUID uuid) {
        CacheSnapshot snapshot = current;
        return snapshot == null ? Optional.empty() : snapshot.getAccount(uuid);
    }

    public boolean isWhitelisted(UUID uuid, String serverName) {
        CacheSnapshot snapshot = current;
        return snapshot != null && snapshot.isWhitelisted(uuid, serverName);
    }
}
