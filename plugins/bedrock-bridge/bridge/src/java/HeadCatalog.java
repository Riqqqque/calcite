package org.calcite.bedrock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineCustomSkullsEvent;
import org.geysermc.geyser.registry.BlockRegistries;

/** A small server-owner list in addition to Geyser's native custom_mappings/*.json. */
final class HeadCatalog implements EventRegistrar {
    private static final String GUIDE = """
        # Custom player heads for Bedrock. Add one Minecraft texture hash or
        # textures.minecraft.net/texture/ URL per line, then restart Calcite.
        # Geyser fetches missing skins, caches them and builds a Bedrock pack.
        # Keep custom content enabled in config.yml. Accept the pack when joining.
        # For usernames, UUIDs or profiles, use Geyser's custom_mappings/*.json.
        """;
    private static final int MAX_BYTES = 64 * 1024;
    static final int MAX_HEADS = 256;
    private static final Pattern TEXTURE = Pattern.compile(
            "(?:(?:https?://)?textures\\.minecraft\\.net/texture/)?([0-9a-f]{32,64})",
            Pattern.CASE_INSENSITIVE);
    final List<String> hashes;

    HeadCatalog(List<String> hashes) {
        this.hashes = hashes;
    }

    static HeadCatalog load(Path directory) throws IOException {
        Path file = directory.resolve("custom-heads.txt");
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS))
            Files.writeString(file, GUIDE, StandardOpenOption.CREATE_NEW);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath()))
            throw new IOException("Use a regular custom-heads.txt file");
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("custom-heads.txt exceeds 64 KiB");
            return new HeadCatalog(parse(new String(bytes, StandardCharsets.UTF_8)));
        }
    }

    static List<String> parse(String contents) {
        var prefixes = new LinkedHashMap<String, String>();
        int number = 0;
        for (String raw : contents.split("\\R")) {
            ++number;
            if (number == 1 && raw.startsWith("\ufeff")) raw = raw.substring(1);
            String entry = raw.strip();
            if (entry.isEmpty() || entry.startsWith("#")) continue;
            var match = TEXTURE.matcher(entry);
            if (!match.matches()) throw new IllegalArgumentException("Invalid head on line " + number);
            String hash = match.group(1).toLowerCase(Locale.ROOT);
            // This Geyser preview uses the first 32 characters as a pack asset ID.
            String existing = prefixes.putIfAbsent(hash.substring(0, 32), hash);
            if (existing != null && !existing.equals(hash))
                throw new IllegalArgumentException("Two heads use the same pack name on line " + number);
            if (prefixes.size() > MAX_HEADS)
                throw new IllegalArgumentException("Use at most 256 entries in custom-heads.txt");
        }
        return List.copyOf(prefixes.values());
    }

    void install(GeyserImpl core) {
        if (!hashes.isEmpty()) core.eventBus().subscribe(this, GeyserDefineCustomSkullsEvent.class, this::register);
    }

    void register(GeyserDefineCustomSkullsEvent event) {
        for (String hash : hashes) event.register(hash, GeyserDefineCustomSkullsEvent.SkullTextureType.SKIN_HASH);
    }

    void report(Path folder) {
        if (hashes.isEmpty()) return;
        var registered = BlockRegistries.CUSTOM_SKULLS.get();
        long loaded = hashes.stream().filter(registered::containsKey).count();
        boolean pack = Files.isRegularFile(folder.resolve("cache/player_skulls.mcpack"), LinkOption.NOFOLLOW_LINKS);
        System.err.println("[Bedrock] Custom heads registered " + loaded + "/" + hashes.size() +
                (pack ? ". Geyser pack present." : ". Geyser pack unavailable."));
        if (loaded != hashes.size() || !pack)
            System.err.println("[Bedrock] Check custom-heads.txt, gameplay.enable-custom-content and texture access.");
    }
}
