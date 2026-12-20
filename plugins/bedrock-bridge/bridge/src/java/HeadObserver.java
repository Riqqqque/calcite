package org.calcite.bedrock;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.nbt.NbtType;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityType;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEntityDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;

/** Observe decoded Java skull updates. The callback must only enqueue the texture hash. */
final class HeadObserver implements AutoCloseable {
    private static final int MAX_PROPERTY = 8192;
    private static final int MAX_ENTITIES = 4096;
    private static final int MAX_PROFILES = 64;
    private static final int MAX_ENCODED = 65536;
    private static final String[] SKIN_PATH = {"textures", "SKIN", "url"};
    private static final Pattern SKIN_URL =
            Pattern.compile("https?://textures\\.minecraft\\.net/texture/([a-fA-F0-9]{32,64})");

    private volatile Consumer<String> output;
    private volatile int resume;

    HeadObserver(Consumer<String> output) {
        this.output = Objects.requireNonNull(output);
    }

    void observe(Packet packet) {
        if (output == null) return;
        try {
            if (packet instanceof ClientboundBlockEntityDataPacket update) {
                if (update.getType() == BlockEntityType.SKULL) {
                    String hash = hashFromProfile(property(update.getNbt()));
                    if (hash != null) offer(hash);
                }
            } else if (packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
                scan(chunk);
            }
        } catch (RuntimeException malformed) {
            // Collecting an optional texture must never interrupt game packet delivery.
        }
    }

    private void scan(ClientboundLevelChunkWithLightPacket chunk) {
        var entries = chunk.getBlockEntities();
        if (entries == null || entries.length == 0) return;
        // Rotate after an oversized packet without remembering a world or a chunk.
        int next = resume % entries.length;
        int inspected = Math.min(MAX_ENTITIES, entries.length);
        int profiles = MAX_PROFILES;
        int remaining = MAX_ENCODED;
        HashSet<String> seen = null;
        for (int i = 0; i < inspected; i++) {
            int index = next;
            if (++next == entries.length) next = 0;
            var entry = entries[index];
            if (entry == null || entry.getType() != BlockEntityType.SKULL) continue;
            String value = property(entry.getNbt());
            if (value == null) continue;
            if (profiles == 0 || value.length() > remaining) {
                resume = index;
                return;
            }
            profiles--;
            remaining -= value.length();
            String hash = hashFromProfile(value);
            if (hash == null) continue;
            if (seen == null) seen = new HashSet<>();
            if (seen.add(hash)) offer(hash);
        }
        if (inspected < entries.length) resume = next;
    }

    private static String property(NbtMap tag) {
        if (tag == null) return null;
        var properties = tag.getCompound("profile").getList("properties", NbtType.COMPOUND);
        if (properties.size() > 16) return null;
        String value = null;
        for (var property : properties) {
            if (!"textures".equals(property.getString("name"))) continue;
            if (value != null) return null;
            value = property.getString("value");
            if (value.isEmpty() || value.length() > MAX_PROPERTY) return null;
        }
        return value;
    }

    /** Accept only a Bedrock-visible skin URL on the official texture host. Never fetch the URL. */
    static String hashFromProfile(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_PROPERTY) return null;
        try {
            byte[] raw = Base64.getDecoder().decode(value);
            if (raw.length % 3 != 0) {
                // Java's decoder otherwise accepts nonzero unused bits in the last character.
                var encoder = Base64.getEncoder();
                if (!value.endsWith("=")) encoder = encoder.withoutPadding();
                if (!encoder.encodeToString(raw).equals(value)) return null;
            }
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            try (var reader = new JsonReader(new StringReader(json))) {
                reader.setStrictness(Strictness.STRICT);
                reader.setNestingLimit(16);
                String url = readSkin(reader, 0);
                if (url == null || reader.peek() != JsonToken.END_DOCUMENT) return null;
                var match = SKIN_URL.matcher(url);
                return match.matches() ? match.group(1).toLowerCase(Locale.ROOT) : null;
            }
        } catch (IOException | RuntimeException invalid) {
            return null;
        }
    }

    private static String readSkin(JsonReader reader, int depth) throws IOException {
        if (depth == SKIN_PATH.length) return reader.peek() == JsonToken.STRING ? reader.nextString() : null;
        if (reader.peek() != JsonToken.BEGIN_OBJECT) return null;
        reader.beginObject();
        String result = null;
        while (reader.hasNext()) {
            if (!SKIN_PATH[depth].equals(reader.nextName())) {
                reader.skipValue();
                continue;
            }
            if (result != null) return null; // An ambiguous texture is not a mapping.
            result = readSkin(reader, depth + 1);
            if (result == null) return null;
        }
        reader.endObject();
        return result;
    }

    private synchronized void offer(String hash) {
        if (output == null) return;
        try {
            output.accept(hash);
        } catch (RuntimeException unavailable) {
            // The catalog writer can stop independently of a game session.
        }
    }

    @Override public synchronized void close() {
        output = null;
    }
}
