package org.calcite.bedrock;

import java.net.IDN;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.cloudburstmc.netty.util.nethernet.EndpointAddress;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionLoginEvent;
import org.geysermc.geyser.api.event.connection.ConnectionRequestEvent;
import org.geysermc.geyser.api.network.AuthType;
import org.geysermc.geyser.session.GeyserSession;

/** Controls the Bedrock listener only. The downstream server always stays on loopback. */
final class PlayerAccess implements EventRegistrar {
    enum Scope { LOCAL, LAN, PUBLIC }

    final Scope scope;
    final String bind;
    final List<String> advertised;
    final boolean useStun;
    final AuthType auth;
    private final int javaPort;
    private volatile boolean accepting;

    PlayerAccess(Scope requested, String address, String advertise, AuthType auth,
                 int javaPort, String localOverride) throws Exception {
        if (localOverride != null && !"1".equals(localOverride))
            throw new IllegalArgumentException("Set CALCITE_BEDROCK_LOCAL_TEST to 1 or unset it");
        if (auth != AuthType.ONLINE && auth != AuthType.FLOODGATE)
            throw new IllegalArgumentException("Unsupported sign-in mode");
        this.scope = localOverride == null ? requested : Scope.LOCAL;
        this.auth = auth;
        this.javaPort = javaPort;
        this.bind = listener(scope, address);
        if (scope != Scope.PUBLIC) {
            if (localOverride == null && !"auto".equals(advertise))
                throw new IllegalArgumentException("Only public servers can override the advertised address");
            advertised = List.of(bind);
        } else {
            advertised = "auto".equals(advertise) ? List.of() : resolve(advertise);
        }
        useStun = scope == Scope.PUBLIC && advertised.isEmpty();
    }

    static Scope scope(String value) {
        return switch (value) {
            case "local" -> Scope.LOCAL;
            case "lan" -> Scope.LAN;
            case "public" -> Scope.PUBLIC;
            default -> throw new IllegalArgumentException("Unknown access setting");
        };
    }

    static boolean unicast(InetAddress address) {
        return address instanceof Inet4Address && !address.isAnyLocalAddress() &&
            !address.isMulticastAddress() && !address.isLinkLocalAddress() &&
            (address.getAddress()[0] & 255) > 0 && (address.getAddress()[0] & 255) < 224;
    }

    boolean allows(InetAddress address) {
        if (!unicast(address)) return false;
        if (scope == Scope.PUBLIC || address.isLoopbackAddress()) return true;
        if (!address.isSiteLocalAddress()) return false;
        if (scope == Scope.LAN) return true;
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException unavailable) {
            return false;
        }
    }

    // Keep DNS names separate from the local bind address. Reject shorthand and octal IPv4.
    private static InetAddress literal(String value) throws UnknownHostException {
        if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new UnknownHostException();
        InetAddress address = InetAddress.getByName(value);
        if (!value.equals(address.getHostAddress())) throw new UnknownHostException();
        return address;
    }

    boolean onlyPrivateAddresses() {
        return !advertised.isEmpty() && advertised.stream().allMatch(value -> {
            try {
                return EndpointAddress.scope(literal(value)) == EndpointAddress.Scope.PRIVATE;
            } catch (UnknownHostException invalid) {
                return false;
            }
        });
    }

    static String hostname(String raw) {
        String name = IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        if (name.length() > 253 || name.indexOf('.') <= 0 ||
                !name.matches("[a-z0-9.-]+\\.[a-z][a-z0-9-]*"))
            throw new IllegalArgumentException("Use a DNS name without a scheme or port");
        return name;
    }

    static List<String> resolve(String value) throws UnknownHostException {
        InetAddress[] records = value.matches("[0-9.]+")
            ? new InetAddress[] { literal(value) } : InetAddress.getAllByName(hostname(value));
        return advertisedAddresses(records);
    }

    static List<String> advertisedAddresses(InetAddress[] records) throws UnknownHostException {
        var values = new LinkedHashSet<String>();
        for (var address : records) {
            if (!(address instanceof Inet4Address)) continue;
            var scope = EndpointAddress.scope(address);
            if (scope == EndpointAddress.Scope.PUBLIC || scope == EndpointAddress.Scope.PRIVATE)
                values.add(address.getHostAddress());
        }
        if (values.isEmpty() || values.size() > 8) throw new UnknownHostException();
        return List.copyOf(values);
    }

    private static String listener(Scope scope, String value) throws Exception {
        if ("auto".equals(value)) {
            if (scope == Scope.PUBLIC) return "0.0.0.0";
            String found = null;
            for (NetworkInterface device : NetworkInterface.networkInterfaces().toList()) {
                if (!device.isUp() || device.isLoopback() || device.isVirtual() || device.isPointToPoint()) continue;
                for (InetAddress ip : device.inetAddresses().toList()) {
                    if (!(ip instanceof Inet4Address) || !ip.isSiteLocalAddress()) continue;
                    String address = ip.getHostAddress();
                    if (found != null && !found.equals(address))
                        throw new IllegalArgumentException("Choose one active LAN address");
                    found = address;
                }
            }
            if (found == null) throw new IllegalArgumentException("No active LAN address");
            return found;
        }
        if (scope == Scope.PUBLIC && value.equals("0.0.0.0")) return value;
        if (scope != Scope.PUBLIC && value.equals("127.0.0.1")) return value;
        InetAddress address = literal(value);
        NetworkInterface device = NetworkInterface.getByInetAddress(address);
        if (!unicast(address) || address.isLoopbackAddress() ||
                (scope != Scope.PUBLIC && !address.isSiteLocalAddress()) || device == null || !device.isUp())
            throw new IllegalArgumentException("The bind address must be an active interface on this server");
        return address.getHostAddress();
    }

    void install(GeyserImpl core) {
        core.eventBus().subscribe(this, ConnectionRequestEvent.class, this::request);
        core.eventBus().subscribe(this, SessionLoginEvent.class, this::login);
    }

    void open() { accepting = true; }
    void close() { accepting = false; }

    // Refuse nonlocal peers before starting a Microsoft sign-in, then recheck the
    // authenticated session at the last point before the downstream connection.
    void request(ConnectionRequestEvent event) {
        var peer = event.inetSocketAddress();
        if (!accepting || peer == null || !allows(peer.getAddress())) event.setCancelled(true);
    }

    void login(SessionLoginEvent event) {
        if (event.isCancelled()) return;
        var remote = event.remoteServer();
        if (!accepting || remote == null || remote.authType() != auth ||
                !("127.0.0.1".equals(remote.address()) && remote.port() == javaPort) ||
                !(event.connection() instanceof GeyserSession player) || player.isClosed() ||
                player.getAuthData() == null || player.getSocketAddress() == null ||
                !allows(player.getSocketAddress().getAddress()))
            event.setCancelled(true, "Bedrock login unavailable. Check this server's access and sign-in settings.");
    }
}
