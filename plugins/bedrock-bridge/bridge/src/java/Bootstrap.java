package org.calcite.bedrock;

import io.netty.channel.local.LocalAddress;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.NullConfiguration;
import org.geysermc.floodgate.crypto.AesKeyProducer;
import org.geysermc.geyser.GeyserBootstrap;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.GeyserLogger;
import org.geysermc.geyser.api.network.AuthType;
import org.geysermc.geyser.api.util.PlatformType;
import org.geysermc.geyser.command.CommandRegistry;
import org.geysermc.geyser.command.GeyserCommandSource;
import org.geysermc.geyser.command.standalone.StandaloneCloudCommandManager;
import org.geysermc.geyser.configuration.ConfigLoader;
import org.geysermc.geyser.configuration.GeyserConfig;
import org.geysermc.geyser.configuration.GeyserRemoteConfig;
import org.geysermc.geyser.dump.BootstrapDumpInfo;
import org.geysermc.geyser.network.bedrock.GameProtocol;
import org.geysermc.geyser.ping.IGeyserPingPassthrough;
import org.geysermc.geyser.skin.FloodgateSkinUploader;
import org.geysermc.geyser.text.GeyserLocale;
import org.geysermc.geyser.util.metrics.MetricsPlatform;
import org.spongepowered.configurate.CommentedConfigurationNode;

/** Entry point for the native plugin's dedicated JVM thread. */
public final class Bootstrap implements GeyserBootstrap {
    private static final String LOOPBACK = "127.0.0.1";
    private static final Path PLUGINS = Path.of("plugins").toAbsolutePath().normalize();
    private static Bootstrap running;
    private static boolean attempted;
    private static final CancellationException STOPPING = new CancellationException("Server stopping");

    // Only the pinned synchronous registry reads, before a stream is opened.
    // Never interrupt class initialization, background work or another reader.
    private static final Set<String> REGISTRY_READS = Set.of(
        "mappings/item_data_components.json", "mappings/resolvable_item_data_components.json",
        "mappings/blocks.nbt", "mappings/interactions.json", "mappings/items.json",
        "bedrock/block_palette.26_40.nbt", "bedrock/block_palette.26_50.nbt",
        "bedrock/block_palette.26_60.nbt", "bedrock/block_palette.26_70.nbt",
        "bedrock/data_driven_blocks.26_40.nbt", "bedrock/data_driven_blocks.26_50.nbt",
        "bedrock/data_driven_blocks.26_60.nbt", "bedrock/data_driven_blocks.26_70.nbt",
        "bedrock/runtime_item_states.26_40.json", "bedrock/runtime_item_states.26_50.json",
        "bedrock/runtime_item_states.26_60.json", "bedrock/runtime_item_states.26_70.json",
        "bedrock/item_components.26_40.nbt", "bedrock/item_components.26_50.nbt",
        "bedrock/item_components.26_60.nbt", "bedrock/item_components.26_70.nbt",
        "bedrock/item_tags.26_30.json");

    private static native boolean stopRequested();

    private static void checkStartup() {
        if (stopRequested()) throw STOPPING;
    }

    private final BridgeLog log = new BridgeLog();
    private final int javaPort;
    private final int bedrockPort;
    private final String bind;
    private GeyserImpl core;
    private GeyserRemoteConfig config;
    private CommandRegistry commands;
    private boolean identityInstalled;
    private boolean starting;
    private Thread launcher;

    private String startupHint = "[Bedrock] Remove standalone Geyser network overrides and external signaling headers.";

    private Bootstrap(int javaPort, int bedrockPort, String bind) {
        this.javaPort = javaPort;
        this.bedrockPort = bedrockPort;
        this.bind = bind;
    }

    public static synchronized void start(int javaPort) throws Exception {
        if (running != null) return;
        if (attempted) {
            System.err.println("[Bedrock] Restart Calcite before loading the bridge again.");
            throw new IllegalStateException("Restart the server before reloading Bedrock");
        }
        attempted = true;
        Bootstrap boot = null;
        String hint = "[Bedrock] Check that Calcite supplied its bound Java game port.";
        try {
            checkedPort(javaPort);
            hint = "[Bedrock] Set CALCITE_BEDROCK_PORT to one to five digits from 1 through 65535.";
            int port = listenerPort();
            if (port == javaPort) {
                hint = "[Bedrock] Choose a port in plugins/bedrock/config.toml different from the Java port.";
                throw new IllegalArgumentException("Use separate game ports");
            }
            hint = "[Bedrock] Set bind in plugins/bedrock/config.toml to one active private IPv4 address on this host.";
            String address = bindAddress();
            checkStartup();

            hint = "[Bedrock] Check the JDK and install matching bridge, identity and Geyser files.";
            Thread.currentThread().setContextClassLoader(Bootstrap.class.getClassLoader());
            System.setProperty("log4j2.shutdownHookEnabled", "false");
            System.setProperty("java.awt.headless", "true");
            System.setProperty("geyserNetherNetLogLevel", "OFF");
            // Keep the standalone terminal and file appender out of the embedded JVM.
            var context = Configurator.initialize(new NullConfiguration());
            if (context == null || !(context.getConfiguration() instanceof NullConfiguration)) {
                throw new IllegalStateException("Failed to isolate library logging");
            }
            checkStartup();
            FloodgateSkinUploader.verifyLocalPolicy();
            boot = new Bootstrap(javaPort, port, address);
            boot.open();
            running = boot;
        } catch (Exception | Error failure) {
            // The pinned registry readers wrap a failed open in AssertionError.
            // Keep unrelated failures and any suppressed cleanup failure visible.
            boolean cancelled = failure == STOPPING ||
                (failure.getClass() == AssertionError.class && failure.getCause() == STOPPING);
            if (cancelled && failure.getSuppressed().length == 0 && STOPPING.getSuppressed().length == 0) {
                // The owner will still call stop(). Publish no partial instance.
                if (boot != null) boot.cancelStartup();
                return;
            }
            // Only fixed hints are safe here. Library exceptions can include
            // network details, local paths and signed account data.
            System.err.println(boot == null ? hint : boot.startupHint);
            if (boot != null) {
                try {
                    boot.cancelStartup();
                } catch (Exception | Error closing) {
                    System.err.println("[Bedrock] Startup cleanup failed. Stop Calcite completely before retrying.");
                    if (closing != failure) failure.addSuppressed(closing);
                }
            }
            throw failure;
        }
    }

    public static synchronized void stop() throws Exception {
        Bootstrap boot = running;
        running = null;
        if (boot != null) boot.close();
    }

    private void open() throws Exception {
        for (String key : List.of("geyserTransport", "geyserSignalingMode", "geyserStunDiscovery",
                "geyserAdvertiseAddresses", "geyserWebrtcPort", "geyserSignalingPort",
                "geyserBroadcastPort", "geyserRaknetPort", "geyserUdpPort", "geyserUdpAddress",
                "pluginUdpPort", "pluginUdpAddress")) {
            if (!System.getProperty(key, "").isEmpty()) {
                throw new IllegalStateException("Remove standalone Geyser network overrides");
            }
        }
        if (System.getenv("GEYSER_ADDITIONAL_HEADERS") != null) {
            throw new IllegalStateException("Remove external signaling headers");
        }

        startupHint = "[Bedrock] Check both plugin directories and their permissions. Keep the Geyser extensions directory empty.";
        for (Path dir : List.of(PLUGINS, getConfigFolder(), PLUGINS.resolve("bedrock_identity"))) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.equals(dir.toRealPath())) {
                throw new IllegalStateException("Unsafe plugin directory");
            }
        }
        Path extensions = getConfigFolder().resolve("extensions");
        if (Files.notExists(extensions, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(extensions);
        if (!Files.isDirectory(extensions, LinkOption.NOFOLLOW_LINKS) || !extensions.equals(extensions.toRealPath())) {
            throw new IllegalStateException("Unsafe extensions directory");
        }
        try (var entries = Files.newDirectoryStream(extensions)) {
            if (entries.iterator().hasNext()) throw new IllegalStateException("Embedded Geyser extensions are disabled");
        }
        startupHint = "[Bedrock] Check the Bedrock configuration and use the Geyser version bundled with this bridge.";
        checkStartup();
        GeyserLocale.init(this);
        config = new ConfigLoader(this).transformer(this::applySettings).load(GeyserRemoteConfig.class);
        if (config == null) throw new IllegalStateException("Cannot load Bedrock configuration");
        verifySettings();
        checkStartup();
        if (GeyserImpl.getInstance() != null) throw new IllegalStateException("A translator already exists");

        core = GeyserImpl.load(this);
        checkStartup();
        if (GameProtocol.getJavaProtocolVersion() != 779 || GameProtocol.getBedrockCodec(2259) == null) {
            throw new IllegalStateException("This bridge requires Java protocol 779 and Bedrock protocol 2259");
        }

        checkStartup();
        StandaloneCloudCommandManager cloud = new StandaloneCloudCommandManager(core) {
            @Override public boolean hasPermission(GeyserCommandSource source, String permission) {
                return switch (permission) {
                    case "geyser.command.stop", "geyser.command.reload", "geyser.command.dump",
                         "geyser.command.connectiontest", "geyser.command.nethernet" -> false;
                    default -> super.hasPermission(source, permission);
                };
            }
        };

        commands = new CommandRegistry(core, cloud);
        checkStartup();
        identityInstalled = true;

        startupHint = "[Bedrock] Check the identity plugin and local support for private startup files.";
        Identity.install(core);
        getSocketAddress();
        // Identity.keyPath validates the platform-specific file on every read.
        // Geyser normally reads this file after opening its listener.
        // Fail before binding if the identity plugin isn't ready.

        new AesKeyProducer().produceFrom(getFloodgateKeyPath());
        checkStartup();
        starting = true;

        startupHint = "[Bedrock] Check bind and port in plugins/bedrock/config.toml. Make sure the port is available.";
        launcher = Thread.currentThread();
        try {
            GeyserImpl.start();
        } finally {
            launcher = null;
        }
        checkStartup();

        startupHint = "[Bedrock] Check the matching identity plugin, Xbox login validation and local signaling settings.";
        Identity.keyLoaded();
        BedrockInbox.install();
        starting = false;
        var skins = core.getSkinUploader();
        if (!core.isEnabled() || core.getCipher() == null || core.getMetrics() != null ||
                skins == null || skins.isAllowSubscribers() || skins.getId() != -1 || skins.getVerifyCode() != null) {
            throw new IllegalStateException("Bedrock authentication or local service policy unavailable");
        }
        var listener = core.getNetherNetServer();
        var advertised = listener == null ? null : listener.advertised();
        if (advertised == null || advertised.builtin() == null || advertised.nxs() != null ||
                advertised.builtin().stun() || config.bedrock().signaling().port() != bedrockPort) {
            throw new IllegalStateException("Bedrock local signaling unavailable");
        }

        startupHint = "[Bedrock] Check the bridge and identity plugin versions before opening Bedrock logins.";
        cloud.fireRegisterPermissionsEvent();
        checkStartup();
        Identity.openAdmissions();
        System.err.println("[Bedrock] Local signaling started with Xbox authentication and protocol 779");
        if (LOOPBACK.equals(bind)) {
            System.err.println("[Bedrock] Loopback test only. NetherNet play needs a local network interface.");
        }
    }

    private void cancelStartup() throws Exception {
        // The translator will no longer read the temporary key. Release it
        // before third-party shutdown, even if that shutdown later blocks.
        try {
            if (identityInstalled) Identity.keyLoaded();
        } finally {
            close();
        }
    }

    private void close() throws Exception {
        if (identityInstalled) Identity.closeAdmissions();
        try {
            if (core != null) {
                try {
                    // Geyser marks itself enabled only after start returns.
                    if (starting && !core.isEnabled() && core.getScheduledThread() != null) {
                        core.disable();
                    }
                } finally {
                    core.shutdown();
                }
            }
        } finally {
            if (identityInstalled) {
                identityInstalled = false;
                Identity.close();
            }
        }
    }

    private void applySettings(CommentedConfigurationNode root) {
        var bedrock = root.node("bedrock");
        bedrock.node("address").raw(bind);
        bedrock.node("port").raw(bedrockPort);
        bedrock.node("webrtc-port").raw(0);
        bedrock.node("transport").raw("nethernet");
        bedrock.node("signaling", "mode").raw("builtin");
        bedrock.node("signaling", "advertise-addresses").raw(List.of(bind));
        bedrock.node("signaling", "stun-discovery").raw(false);
        root.node("java", "auth-type").raw("floodgate");
        root.node("java", "address").raw(LOOPBACK);
        root.node("java", "port").raw(javaPort);
        root.node("java", "forward-hostname").raw(false);
        root.node("advanced", "java", "use-haproxy-protocol").raw(false);
        root.node("advanced", "resource-pack-urls").raw(List.of());
        root.node("advanced", "cache-images").raw(0);
        var network = root.node("advanced", "bedrock");
        network.node("broadcast-port").raw(0);
        network.node("prefer-signaling-proxy-address").raw(false);
        network.node("validate-bedrock-login").raw(true);
        network.node("use-waterdogpe-forwarding").raw(false);
        network.node("nethernet-debug").raw(false);
        network.node("haproxy-protocol-whitelisted-ips").raw(List.of());
        network.node("signaling-trusted-proxies").raw(List.of());
        network.node("webrtc-proxy-protocol-relays").raw(List.of());
        root.node("motd", "primary-motd").raw(primary);
        root.node("motd", "secondary-motd").raw(secondary);
        root.node("motd", "passthrough-motd").raw(false);
        root.node("motd", "passthrough-player-counts").raw(false);
        root.node("saved-user-logins").raw(List.of());
        root.node("notify-on-new-bedrock-update").raw(false);
        root.node("log-player-ip-addresses").raw(false);
        root.node("enable-metrics").raw(false);
        root.node("debug-mode").raw(false);
    }

    private void verifySettings() {
        var bedrock = config.bedrock();
        var network = config.advanced().bedrock();
        var signaling = bedrock.signaling();
        if (!bedrock.address().equals(bind) || bedrock.port() != bedrockPort || bedrock.webrtcPort() != 0 ||
                bedrock.transport() != GeyserConfig.BedrockConfig.Transport.NETHERNET ||
                signaling.mode() != GeyserConfig.SignalingConfig.Mode.BUILTIN || signaling.stunDiscovery() ||
                !signaling.advertiseAddresses().equals(List.of(bind))) {
            throw new IllegalStateException("Unexpected NetherNet listener configuration");
        }
        if (!network.validateBedrockLogin() || network.useWaterdogpeForwarding() ||
                network.preferSignalingProxyAddress() ||
                !network.signalingTrustedProxies().isEmpty() || !network.haproxyProtocolWhitelistedIps().isEmpty() ||
                !network.webrtcProxyProtocolRelays().isEmpty() || config.advanced().java().useHaproxyProtocol() ||
                config.java().authType() != AuthType.FLOODGATE || !LOOPBACK.equals(config.java().address()) ||
                config.java().port() != javaPort || config.java().forwardHostname()) {
            throw new IllegalStateException("Unexpected Bedrock authentication configuration");
        }
        if (config.enableMetrics() || config.logPlayerIpAddresses() || config.debugMode() ||
                config.notifyOnNewBedrockUpdate() || config.advanced().cacheImages() != 0 ||
                !config.advanced().resourcePackUrls().isEmpty() || network.nethernetDebug() ||
                !config.savedUserLogins().isEmpty()) {
            throw new IllegalStateException("Unexpected diagnostic or account settings");
        }
    }

    private static String configuredBind = LOOPBACK;
    private static int configuredPort = 19132;
    private static String primary = "Calcite";
    private static String secondary = "Bedrock Bridge";

    // Native code supplies the single startup snapshot after Calcite merges
    // defaults. Configuration data is never interpreted as JVM options.
    public static synchronized void configure(byte[] encoded) {
        if (attempted) throw new IllegalStateException("Already started");
        String[] fields = new String(encoded, java.nio.charset.StandardCharsets.UTF_8).split("\n", -1);
        if (fields.length != 5 || !(fields[2].equals("local") || fields[2].equals("lan"))) {
            throw new IllegalArgumentException("Invalid bridge settings");
        }
        configuredBind = fields[0];
        configuredPort = checkedPort(Integer.parseInt(fields[1]));
        // Existing test environments may always narrow access to this device.
        Identity.restrictToDevice(fields[2].equals("local"));
        primary = fields[3];
        secondary = fields[4];
    }

    private static String privateAddress() throws Exception {
        String found = null;
        for (NetworkInterface device : NetworkInterface.networkInterfaces().toList()) {
            if (!device.isUp() || device.isLoopback() || device.isVirtual() || device.isPointToPoint()) continue;
            for (InetAddress ip : device.inetAddresses().toList()) {
                if (!(ip instanceof Inet4Address) || !ip.isSiteLocalAddress()) continue;
                String address = ip.getHostAddress();
                if (found != null && !found.equals(address)) {
                    throw new IllegalArgumentException("More than one private address");
                }
                found = address;
            }
        }
        if (found == null) throw new IllegalArgumentException("No active private IPv4 address");
        return found;
    }

    private static int listenerPort() {
        String raw = System.getenv("CALCITE_BEDROCK_PORT");
        if (raw == null) return configuredPort;
        if (!raw.matches("[0-9]{1,5}")) throw new IllegalArgumentException("Invalid Bedrock listener port");
        return checkedPort(Integer.parseInt(raw));
    }

    private static int checkedPort(int value) {
        if (value < 1 || value > 65535) throw new IllegalArgumentException("Invalid game port");
        return value;
    }

    private static String bindAddress() throws Exception {
        String raw = System.getProperty("calcite.bedrock.bind", System.getenv("CALCITE_BEDROCK_BIND"));
        if (raw == null) raw = configuredBind;
        if (raw.equals("auto")) return privateAddress();
        if (raw.equals(LOOPBACK)) return LOOPBACK;
        if (!raw.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) {
            throw new IllegalArgumentException("Use a private local IPv4 interface");
        }
        InetAddress addr = InetAddress.getByName(raw);
        NetworkInterface device = NetworkInterface.getByInetAddress(addr);
        if (!(addr instanceof Inet4Address) || !addr.isSiteLocalAddress() ||
                device == null || !device.isUp()) {
            throw new IllegalArgumentException("No matching active private interface");
        }
        return addr.getHostAddress();
    }

    @Override public SocketAddress getSocketAddress() {
        SocketAddress address = Identity.address();
        if (!(address instanceof LocalAddress)) throw new IllegalStateException("No in-process identity channel");
        return address;
    }

    @Override public void onGeyserInitialize() { onGeyserEnable(); }
    @Override public void onGeyserEnable() {
        throw new IllegalStateException("Restart Calcite to enable the embedded translator");
    }
    @Override public void onGeyserDisable() { onGeyserShutdown(); }
    @Override public void onGeyserShutdown() {
        try {
            stop();
        } catch (Exception failure) {
            throw new IllegalStateException("Bedrock shutdown failed", failure);
        }
    }

    @Override public String getServerPlatform() { return "Calcite"; }
    @Override public String getMinecraftServerVersion() { return "26.4.1"; }
    @Override public String getServerBindAddress() { return LOOPBACK; }
    @Override public int getServerPort() { return javaPort; }
    @Override public InputStream getResourceOrNull(String name) {
        if (Thread.currentThread() == launcher && REGISTRY_READS.contains(name)) checkStartup();
        return GeyserBootstrap.super.getResourceOrNull(name);
    }
    @Override public boolean testFloodgatePluginPresent() {
        // The pinned translator asks on the startup thread after loading its
        // registries and before binding NetherNet. Leave other callers alone.
        if (Thread.currentThread() == launcher) checkStartup();
        return identityInstalled;
    }
    @Override public Path getFloodgateKeyPath() { return Identity.keyPath(); }
    @Override public Path getConfigFolder() { return PLUGINS.resolve("bedrock"); }
    @Override public PlatformType platformType() { return PlatformType.STANDALONE; }
    @Override public GeyserConfig config() { return config; }
    @Override public GeyserLogger getGeyserLogger() { return log; }
    @Override public CommandRegistry getCommandRegistry() { return commands; }
    @Override public IGeyserPingPassthrough getGeyserPingPassthrough() { return null; }
    @Override public MetricsPlatform createMetricsPlatform() { return null; }
    @Override public BootstrapDumpInfo getDumpInfo() { return new BootstrapDumpInfo(); }

    // A player's name, address or signed data can be part of the original
    // message. Only emit fixed categories, never the untrusted text.
    private final class BridgeLog implements GeyserLogger {
        private static void report(String message) {
            String diagnostic = "[Bedrock] Translator error.";
            if (message != null) {
                if (message.contains("signaling")) diagnostic = "[Bedrock] Signaling error.";
                else if (message.contains("WebRTC")) diagnostic = "[Bedrock] WebRTC error.";
                else if (message.contains("Floodgate")) diagnostic = "[Bedrock] Identity error.";
                else if (message.contains("encryption")) diagnostic = "[Bedrock] Authentication error.";
                else if (message.contains("config")) diagnostic = "[Bedrock] Configuration error.";
                else if (message.contains("resource pack")) diagnostic = "[Bedrock] Resource pack error.";
            }
            System.err.println(diagnostic);
        }

        @Override public void severe(String message) { report(message); }
        @Override public void severe(String message, Throwable error) {
            // The pinned translator logs this failure and continues startup.
            if (Thread.currentThread() == launcher &&
                    GeyserLocale.getLocaleStringLog("geyser.auth.floodgate.bad_key").equals(message)) {
                checkStartup();
                startupHint = "[Bedrock] Could not initialize Floodgate. Check the bridge and identity plugins.";
                throw new IllegalStateException("Bedrock identity initialization failed");
            }
            report(message);
        }
        @Override public void error(String message) { report(message); }
        @Override public void error(String message, Throwable error) { report(message); }
        @Override public void warning(String message) { }
        @Override public void info(String message) { }
        @Override public void debug(String message) { }
        @Override public void debug(String message, Object... arguments) { }
        @Override public void setDebug(boolean debug) { }
        @Override public boolean isDebug() { return false; }
    }
}
