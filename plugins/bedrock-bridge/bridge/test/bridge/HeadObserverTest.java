package org.calcite.bedrock;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.nbt.NbtType;
import org.geysermc.mcprotocollib.protocol.data.game.level.LightUpdateData;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityInfo;
import org.geysermc.mcprotocollib.protocol.data.game.level.block.BlockEntityType;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundBlockEntityDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundLevelChunkWithLightPacket;

/** Offline tests use decoded preview packet types and synthetic public texture names. */
public final class HeadObserverTest {
    private static final String A = "ab12".repeat(16);
    private static final String B = "cd34".repeat(8);
    private static final String HOST = "https://textures.minecraft.net/texture/";
    private static int checks;

    private static void check(boolean pass, String name) {
        if (!pass) throw new AssertionError(name);
        checks++;
    }

    private static String encode(String raw) {
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static String json(String url) {
        return "{\"textures\":{\"SKIN\":{\"url\":\"" + url + "\"}}}";
    }

    private static String profile(String hash) {
        return encode(json(HOST + hash));
    }

    private static String hash(String raw) {
        return HeadObserver.hashFromProfile(encode(raw));
    }

    private static NbtMap property(String value) {
        return NbtMap.builder().putString("name", "textures").putString("value", value).build();
    }

    private static NbtMap tag(NbtMap... properties) {
        var profile = NbtMap.builder().putList("properties", NbtType.COMPOUND, properties).build();
        return NbtMap.builder().putCompound("profile", profile).build();
    }

    private static ClientboundBlockEntityDataPacket update(BlockEntityType type, NbtMap tag) {
        return new ClientboundBlockEntityDataPacket(Vector3i.ZERO, type, tag);
    }

    private static BlockEntityInfo skull(NbtMap tag) {
        return new BlockEntityInfo(0, 1, 2, BlockEntityType.SKULL, tag);
    }

    private static ClientboundLevelChunkWithLightPacket chunk(BlockEntityInfo... entries) {
        var light = new LightUpdateData(new BitSet(), new BitSet(), new BitSet(), new BitSet(), List.of(), List.of());
        return new ClientboundLevelChunkWithLightPacket(0, 0, new byte[0], Map.of(), entries, light);
    }

    private static void profiles() {
        check(A.equals(hash(json(HOST + A))), "64 hexadecimal digits");
        check(B.equals(hash(json("http://textures.minecraft.net/texture/" + B.toUpperCase(java.util.Locale.ROOT)))),
                "legacy HTTP and uppercase texture identifier");
        check(A.equals(hash("{\"timestamp\":42,\"textures\":{\"CAPE\":{},\"SKIN\":{\"metadata\":{\"model\":\"slim\"}," +
                "\"url\":\"" + HOST + A + "\"}}}")), "ignore unrelated fields");
        check(hash(json("https://textures.minecraft.net.invalid/texture/" + A)) == null, "reject host lookalike");
        for (String url : List.of(HOST + A + "?key=x", HOST + B + "#fragment", HOST + B + "/x",
                HOST + B.substring(1), HOST + A + "a", HOST + "z".repeat(40), HOST + " " + A,
                HOST + A + "\\n", HOST + A + "\\u0000", HOST + A + " ", HOST + "../" + A,
                "https://textures.minecraft.net:443/texture/" + B, "https://textures.minecraft.net@host.invalid/texture/" + A,
                "https://user@textures.minecraft.net/texture/" + A, "https://textures.minecraft.net./texture/" + A,
                "https://TEXTURES.MINECRAFT.NET/texture/" + A, "//textures.minecraft.net/texture/" + A,
                "file:///texture/" + A, "https://textures.minecraft.net/texture/%61" + B)) {
            check(hash(json(url)) == null, "nonliteral texture URL");
        }
        for (String raw : List.of("null", "{}", "[]", "{unquoted:0}", "{\"textures\":null}",
                "{\"textures\":{\"SKIN\":{\"url\":23}}}", "{\"textures\":{\"CAPE\":{\"url\":\"" + HOST + A + "\"}}}",
                "{\"textures\":{\"SKIN\":{\"url\":\"" + HOST + A + "\",\"url\":\"" + HOST + B + "\"}}}",
                "{\"textures\":{\"SKIN\":{\"url\":\"" + HOST + A + "\"},\"SKIN\":{}}}",
                "{\"textures\":{\"SKIN\":{\"url\":\"" + HOST + A + "\"}},\"textures\":{}}",
                json(HOST + A) + json(HOST + B), "// comment\n" + json(HOST + A),
                "{\"other\":" + "[".repeat(24) + "0" + "]".repeat(24) + "," + json(HOST + A).substring(1))) {
            check(hash(raw) == null, "wrong JSON structure");
        }
        check(HeadObserver.hashFromProfile(null) == null, "missing property");
        check(HeadObserver.hashFromProfile("%%") == null, "invalid base64");
        check(HeadObserver.hashFromProfile(profile(A) + "\n") == null, "MIME wrapping rejected");
        String padded = json(HOST + A);
        while (padded.length() % 3 != 1) padded += " ";
        String bare = encode(padded).replace("=", "");
        check(A.equals(HeadObserver.hashFromProfile(bare)), "canonical unpadded property");
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        String noncanonical = bare.substring(0, bare.length() - 1) + alphabet.charAt(alphabet.indexOf(bare.charAt(bare.length() - 1)) + 1);
        check(HeadObserver.hashFromProfile(noncanonical) == null, "unused base64 bits");
        byte[] malformed = ("{\"x\":\"a\"," + json(HOST + A).substring(1)).getBytes(StandardCharsets.UTF_8);
        malformed[6] = (byte) 0xff;
        check(HeadObserver.hashFromProfile(Base64.getEncoder().encodeToString(malformed)) == null, "strict UTF-8");
        String raw = json(HOST + A);
        String limit = raw + " ".repeat(6144 - raw.length());
        check(encode(limit).length() == 8192 && A.equals(hash(limit)), "encoded size boundary");
        check(hash(limit + " ") == null, "oversized property");
    }

    public static void main(String[] args) {
        profiles();
        var found = new ArrayList<String>();
        var observer = new HeadObserver(found::add);
        var tagA = tag(property(profile(A)));
        var tagB = tag(property(profile(B)));
        var item = update(BlockEntityType.SKULL, tagA);
        observer.observe(item);
        check(found.equals(List.of(A)), "confirmed block entity");
        check(item.getNbt() == tagA, "original NBT retained on packet");
        found.clear();
        observer.observe(null);
        observer.observe(update(BlockEntityType.CHEST, tagA));
        observer.observe(update(BlockEntityType.SKULL, NbtMap.EMPTY));
        observer.observe(update(BlockEntityType.SKULL, tag(property(profile(A)), property(profile(B)))));
        observer.observe(update(BlockEntityType.SKULL, tag(property("invalid"))));
        var excess = Collections.nCopies(17, property(profile(A))).toArray(NbtMap[]::new);
        observer.observe(update(BlockEntityType.SKULL, tag(excess)));
        observer.observe(update(BlockEntityType.SKULL, NbtMap.builder().putString("profile", profile(A)).build()));
        check(found.isEmpty(), "unreadable, unrelated, oversized and ambiguous tags ignored");
        var data = new BlockEntityInfo[] {skull(null), skull(tagA), new BlockEntityInfo(1, 2, 3, BlockEntityType.CHEST, tagB),
                skull(tagA), skull(tagB)};
        var packet = chunk(data);
        observer.observe(packet);
        check(found.equals(List.of(A, B)), "chunk discovers both hashes once");
        check(packet.getBlockEntities() == data && data[1].getNbt() == tagA, "no mutation of chunk data");
        observer.close();
        observer.close();
        observer.observe(item);
        observer.observe(packet);
        check(found.equals(List.of(A, B)), "retired observer never emits");
        found.clear();
        try (var bounded = new HeadObserver(found::add)) {
            var many = new BlockEntityInfo[65];
            Arrays.fill(many, skull(tagA));
            many[64] = skull(tagB);
            bounded.observe(chunk(many));
            check(found.equals(List.of(A)), "bounded profile count");
            bounded.observe(chunk(many));
            check(found.contains(B), "overload rotates on a subsequent delivery");
        }
        found.clear();
        try (var bounded = new HeadObserver(found::add)) {
            var many = new BlockEntityInfo[4097];
            Arrays.fill(many, new BlockEntityInfo(1, 2, 3, BlockEntityType.CHEST, tagA));
            many[4096] = skull(tagB);
            bounded.observe(chunk(many));
            check(found.isEmpty(), "bounded metadata scan");
            bounded.observe(chunk(many));
            check(found.equals(List.of(B)), "large chunk tail recovered");
        }
        found.clear();
        try (var bounded = new HeadObserver(found::add)) {
            String raw = json(HOST + A);
            var large = skull(tag(property(encode(raw + " ".repeat(6144 - raw.length())))));
            var many = new BlockEntityInfo[9];
            Arrays.fill(many, large);
            many[8] = skull(tagB);
            bounded.observe(chunk(many));
            check(found.equals(List.of(A)), "packet byte budget");
            bounded.observe(chunk(many));
            check(found.contains(B), "byte budget recovers");
        }
        found.clear();
        try (var isolated = new HeadObserver(value -> {
            if (A.equals(value)) throw new IllegalStateException("queue closed");
            found.add(value);
        })) {
            isolated.observe(packet);
            check(found.equals(List.of(B)), "one failed offer does not break the packet");
        }
        System.out.println("Passed " + checks + " offline head observer checks");
    }
}
