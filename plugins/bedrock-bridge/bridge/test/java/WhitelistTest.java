package org.calcite.bedrock;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public final class WhitelistTest {
    private static int checks;
    private static final long NOW = 1_800_000_000_000L;
    private static final long ACCOUNT = 123456789L;
    private static final String TAG = "Blue Sky";
    private static final String NAME = ".Blue_Sky";

    private static void check(boolean value) {
        if (!value) throw new AssertionError("Whitelist check " + checks);
        checks++;
    }

    private static void request(Path file, String text, long age) throws IOException {
        Files.writeString(file, text);
        Files.setLastModifiedTime(file, FileTime.fromMillis(NOW - age));
    }

    private static void exercise(Path directory) throws IOException {
        var lookup = new WhitelistLookup(directory, () -> NOW);
        var request = directory.resolve(WhitelistLookup.REQUEST);
        var result = directory.resolve(WhitelistLookup.RESULT);
        var list = directory.resolve("whitelist.json");
        Files.writeString(list, "[]\n");
        try {
            check(!lookup.save(TAG, ACCOUNT, NAME, NOW));
            for (String other : new String[] {"", " ", "Blue sky", "Blue_Sky", "Blue Sky ",
                    "Blue Sky\nBlue Sky", "Blue Sky\n\n", "A".repeat(257)}) {
                request(request, other, 10);
                check(!lookup.save(TAG, ACCOUNT, NAME, NOW));
            }
            for (long age : new long[] {-1000, 900_001}) {
                request(request, TAG, age);
                check(!lookup.save(TAG, ACCOUNT, NAME, NOW));
            }
            request(request, "\ufeffBlue Sky\r\n", 900_000);
            check(!lookup.save(TAG, 0, NAME, NOW));
            check(!lookup.save(TAG, -1, NAME, NOW));
            check(!lookup.save(TAG, ACCOUNT, ".Other", NOW));
            check(!lookup.save(null, ACCOUNT, NAME, NOW));
            check(!lookup.save(" ", ACCOUNT, "._", NOW));
            check(!lookup.save("Hi\tthere", ACCOUNT, NAME, NOW));
            check(!Files.exists(result));
            check(lookup.save(TAG, ACCOUNT, NAME, NOW));
            String json = "{\"uuid\":\"" + new UUID(0, ACCOUNT) + "\",\"name\":\".Blue_Sky\"}\n";
            check(Files.readString(result).equals(json));
            check(!lookup.save(TAG, ACCOUNT + 1, NAME, NOW));
            check(Files.readString(result).equals(json));
            Files.delete(result);
            check(Files.readString(request).equals("\ufeffBlue Sky\r\n"));
            check(Files.size(directory.resolve(WhitelistLookup.USED)) == 0);
            var restart = new WhitelistLookup(directory, () -> NOW);
            try {
                check(!restart.save(TAG, ACCOUNT, NAME, NOW));
                check(!Files.exists(result));
            } finally {
                restart.close();
            }
            request(request, TAG, 3000);
            check(lookup.save(TAG, ACCOUNT, NAME, NOW));
            Files.delete(result);
            check(!lookup.save(TAG, ACCOUNT, NAME, NOW));
            request(request, "青空\n", 1000);
            var alternate = Identity.javaName("青空", ACCOUNT);
            check(alternate.startsWith(".-"));
            check(lookup.save("青空", ACCOUNT, alternate, NOW));
            check(Files.readString(result).equals(json.replace(NAME, alternate)));
            Files.delete(result);
            if (java.io.File.separatorChar == '/') {
                request(request, "青空\n", 500);
                var other = directory.resolve("other.txt");
                Files.move(request, other);
                Files.createSymbolicLink(request, other);
                check(!lookup.save("青空", ACCOUNT, alternate, NOW));
                Files.delete(request);
                Files.move(other, request);
                Files.createSymbolicLink(result, other);
                check(!lookup.save("青空", ACCOUNT, alternate, NOW));
                check(!Files.exists(other));
                Files.delete(result);
                var used = directory.resolve(WhitelistLookup.USED);
                Files.delete(used);
                Files.createSymbolicLink(used, other);
                check(!lookup.save("青空", ACCOUNT, alternate, NOW));
                check(!Files.exists(result) && !Files.exists(other));
                Files.delete(used);
            }
            long now = System.nanoTime();
            check(lookup.warningDue(now));
            check(!lookup.warningDue(now + TimeUnit.SECONDS.toNanos(59)));
            check(lookup.warningDue(now + TimeUnit.MINUTES.toNanos(1)));
            check(Files.readString(list).equals("[]\n"));
        } finally {
            lookup.close();
        }
    }

    private static void replacement(Path directory, boolean cancel) throws IOException {
        var request = directory.resolve(WhitelistLookup.REQUEST);
        var result = directory.resolve(WhitelistLookup.RESULT);
        request(request, TAG, 300);
        int[] reads = {0};
        var lookup = new WhitelistLookup(directory, () -> {
            // Cancel before consuming the request, or replace it just before publication.
            if (++reads[0] == (cancel ? 2 : 3)) {
                try {
                    if (cancel) Files.delete(request);
                    else request(request, "Blue Sun", 100);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
            return NOW;
        });
        try {
            check(!lookup.save(TAG, ACCOUNT, NAME, NOW));
            check(!Files.exists(result));
            if (cancel) {
                check(!Files.exists(request));
            } else {
                check(Files.readString(request).equals("Blue Sun"));
                check(lookup.save("Blue Sun", ACCOUNT + 1, ".Blue_Sun", NOW));
                check(Files.readString(result).contains(".Blue_Sun"));
            }
        } finally {
            lookup.close();
        }
    }

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("lookup-").toRealPath();
        try {
            exercise(directory);
            var expired = new WhitelistLookup(directory, () -> NOW + 1);
            try {
                request(directory.resolve(WhitelistLookup.REQUEST), TAG, 900_000);
                Files.deleteIfExists(directory.resolve(WhitelistLookup.USED));
                check(!expired.save(TAG, ACCOUNT, NAME, NOW));
            } finally {
                expired.close();
            }
            replacement(directory, true);
            replacement(directory, false);
        } finally {
            try (var entries = Files.list(directory)) {
                for (Path file : entries.toList()) Files.delete(file);
            }
            Files.delete(directory);
        }
        System.out.println("Whitelist checks passed " + checks);
    }
}
