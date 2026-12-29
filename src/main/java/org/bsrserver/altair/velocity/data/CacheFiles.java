package org.bsrserver.altair.velocity.data;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class CacheFiles {
    static final String CURRENT_NAME = "dataCache-v2.dat";
    private static final long MAX_FILE_BYTES = 16 * 1024 * 1024L;
    private static final Set<Class<?>> ALLOWED = Set.of(Cache.class, Account.class, MinecraftProfile.class,
            ServerGroup.class, ServerInfo.class, Role.class, Enum.class, String.class, Number.class, Integer.class,
            Boolean.class, UUID.class, LocalDate.class, Instant.class, HashMap.class, ArrayList.class,
            Object[].class, Map.Entry[].class);

    private CacheFiles() {}

    private static ObjectInputFilter.Status filter(ObjectInputFilter.FilterInfo info) {
        // Bound reads and allocations before accepting an on-disk snapshot.
        if (info.depth() > 128 || info.references() > 1_000_000 || info.arrayLength() > 262_144
                || info.streamBytes() > MAX_FILE_BYTES) return ObjectInputFilter.Status.REJECTED;
        Class<?> type = info.serialClass();
        if (type == null) return ObjectInputFilter.Status.UNDECIDED;
        if (ALLOWED.contains(type) || type.getName().equals("java.time.Ser")) return ObjectInputFilter.Status.ALLOWED;
        return ObjectInputFilter.Status.REJECTED;
    }

    static CacheSnapshot read(Path file) throws IOException, ClassNotFoundException {
        return new CacheSnapshot(decode(file));
    }

    private static Cache decode(Path file) throws IOException, ClassNotFoundException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) {
            throw new IOException("Invalid cache file");
        }
        try (var input = new ObjectInputStream(new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)))) {
            input.setObjectInputFilter(CacheFiles::filter);
            if (!(input.readObject() instanceof Cache cache)) {
                throw new IOException("Invalid cache stream");
            }
            return cache;
        } catch (StackOverflowError e) {
            // A corrupt local stream can trigger recursive Java collection behavior while being read.
            throw new IOException("Invalid recursive cache stream");
        }
    }

    static void write(Path file, CacheSnapshot snapshot) throws IOException {
        Path staging = Files.createTempFile(file.getParent(), ".altair-cache-", ".tmp");
        try {
            try (var disk = new FileOutputStream(staging.toFile());
                 var output = new ObjectOutputStream(new BufferedOutputStream(disk))) {
                snapshot.writeRows(output);
                output.flush();
                if (disk.getChannel().size() > MAX_FILE_BYTES) throw new IOException("Cache exceeds size limit");
                disk.getFD().sync();
            }
            // A small byte stream can still exceed the reader's reference/array limits. Never replace
            // the last readable cache with a file this exact loader would reject on restart.
            try {
                decode(staging);
            } catch (ClassNotFoundException e) {
                throw new IOException("Could not read staging cache", e);
            }
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
