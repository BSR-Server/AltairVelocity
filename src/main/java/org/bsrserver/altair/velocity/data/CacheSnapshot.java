package org.bsrserver.altair.velocity.data;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** Owns a validated set of raw rows and compact reverse indexes; never mutates after publication. */
final class CacheSnapshot {
    private final Cache rows;
    private final Map<Integer, Set<Integer>> groupMembers = new HashMap<>();
    private final Map<Integer, List<Integer>> childGroups = new HashMap<>();
    private final Map<Integer, List<Integer>> groupsByServer = new HashMap<>();

    CacheSnapshot(Cache input) {
        // No shared references with a previous refresh. The only mutable row returned to callers is copied.
        var accounts = new HashMap<>(input.getAccountHashMap());
        accounts.forEach((id, account) -> require(id != null && account != null && id.equals(account.getAccountId())
                && account.getRole() != null && account.getIsBanned() != null && account.getIsActive() != null,
                "invalid account record"));
        var profiles = new HashMap<>(input.getMinecraftProfileHashMap());
        profiles.forEach((uuid, profile) -> require(uuid != null && profile != null && uuid.equals(profile.getUuid())
                && accounts.containsKey(profile.getAccountId()), "invalid profile or unknown binding account"));
        var servers = new HashMap<>(input.getServerInfoHashMap());
        var serverIds = new HashSet<Integer>();
        servers.forEach((name, server) -> require(name != null && !name.isBlank() && server != null
                && name.equals(server.getServerName()) && server.getServerId() != null
                && server.getFoundationDate() != null
                && serverIds.add(server.getServerId()), "invalid or conflicting server record"));

        var groups = new LinkedHashMap<Integer, ServerGroup>();
        for (ServerGroup row : input.getServerGroups()) {
            require(row != null && row.getGroupId() != null && row.getName() != null, "invalid group record");
            var group = new ServerGroup();
            group.setGroupId(row.getGroupId());
            group.setName(row.getName());
            group.setParents(uniqueIds(row.getParents()));
            group.setServers(uniqueIds(row.getServers()));
            group.setAccounts(uniqueIds(row.getAccounts()));
            var previous = groups.putIfAbsent(group.getGroupId(), group);
            require(previous == null || previous.equals(group), "conflicting group ID");
        }

        for (ServerGroup group : groups.values()) {
            int id = group.getGroupId();
            groupMembers.put(id, Set.copyOf(group.getAccounts()));
            require(accounts.keySet().containsAll(group.getAccounts()), "unknown group account");
            for (int parent : group.getParents()) {
                require(groups.containsKey(parent), "unknown parent group");
                childGroups.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(id);
            }
            for (int server : group.getServers()) {
                require(serverIds.contains(server), "unknown group server");
                groupsByServer.computeIfAbsent(server, ignored -> new ArrayList<>()).add(id);
            }
        }

        var quotes = new ArrayList<String>();
        for (String quote : input.getQuotations()) {
            quotes.add(Objects.requireNonNull(quote));
        }
        rows = Cache.builder().accountHashMap(accounts).minecraftProfileHashMap(profiles).serverInfoHashMap(servers)
                .serverGroups(new ArrayList<>(groups.values())).quotations(quotes).build();
    }

    private static List<Integer> uniqueIds(List<Integer> input) {
        // Sorting also makes duplicate group rows comparable irrespective of relation order.
        var ids = new TreeSet<Integer>();
        for (Integer id : input) {
            ids.add(Objects.requireNonNull(id));
        }
        return new ArrayList<>(ids);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }

    void writeRows(ObjectOutputStream output) throws IOException {
        output.writeObject(rows);
    }

    private Account account(UUID uuid) {
        MinecraftProfile profile = rows.getMinecraftProfileHashMap().get(uuid);
        if (profile == null || profile.getScheduledDeletionAt() != null) return null;
        return rows.getAccountHashMap().get(profile.getAccountId());
    }

    Optional<Account> getAccount(UUID uuid) {
        Account account = account(uuid);
        if (account == null) return Optional.empty();
        var copy = new Account();
        copy.setAccountId(account.getAccountId());
        copy.setUsername(account.getUsername());
        copy.setRole(account.getRole());
        copy.setIsBanned(account.getIsBanned());
        copy.setIsActive(account.getIsActive());
        return Optional.of(copy);
    }

    Optional<ServerInfo> getServerInfo(String name) {
        return Optional.ofNullable(rows.getServerInfoHashMap().get(name));
    }

    String randomQuotation() {
        List<String> quotes = rows.getQuotations();
        return quotes.isEmpty() ? "" : quotes.get(ThreadLocalRandom.current().nextInt(quotes.size()));
    }

    boolean isWhitelisted(UUID uuid, String name) {
        Account account = account(uuid);
        ServerInfo server = rows.getServerInfoHashMap().get(name);
        if (account == null || server == null) return false;

        // A member inherits a target if any of their groups is reachable from a direct grant,
        // following parent -> child edges. Enqueue each ID at most once, including in cycles.
        int accountId = account.getAccountId();
        var pending = new ArrayDeque<Integer>();
        var visited = new HashSet<Integer>();
        enqueue(groupsByServer.get(server.getServerId()), visited, pending);
        while (!pending.isEmpty()) {
            int group = pending.removeFirst();
            if (groupMembers.get(group).contains(accountId)) return true;
            enqueue(childGroups.get(group), visited, pending);
        }
        return false;
    }

    private static void enqueue(List<Integer> next, Set<Integer> visited, Deque<Integer> pending) {
        if (next == null) return;
        for (int id : next) {
            if (visited.add(id)) pending.addLast(id);
        }
    }

    String summary() {
        return "Cache: accounts=" + rows.getAccountHashMap().size() + ", profiles=" + rows.getMinecraftProfileHashMap().size()
                + ", servers=" + rows.getServerInfoHashMap().size() + ", groups=" + groupMembers.size()
                + ", quotations=" + rows.getQuotations().size();
    }
}
