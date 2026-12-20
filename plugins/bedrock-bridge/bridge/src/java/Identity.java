package org.calcite.bedrock;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.GlobalEventExecutor;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.geysermc.floodgate.crypto.AesKeyProducer;
import org.geysermc.floodgate.util.BedrockData;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.bedrock.SessionDisconnectEvent;
import org.geysermc.geyser.api.event.bedrock.SessionLoginEvent;
import org.geysermc.geyser.api.network.AuthType;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftPacket;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftTypes;
import org.geysermc.mcprotocollib.protocol.data.handshake.HandshakeIntent;
import org.geysermc.mcprotocollib.protocol.packet.handshake.serverbound.ClientIntentionPacket;
import org.geysermc.mcprotocollib.protocol.packet.login.serverbound.ServerboundHelloPacket;

/** One in-process connection per Xbox-authenticated Geyser session. */
public final class Identity implements EventRegistrar {
    private static final int MAX_LOGIN = 16384;
    private static final long PENDING_NS = TimeUnit.SECONDS.toNanos(10);
    private static final long CLOSE_NS = TimeUnit.SECONDS.toNanos(1);
    private static volatile Identity current;
    private static final String LOCAL_TEST_ENV = "CALCITE_BEDROCK_LOCAL_TEST";
    private static final boolean LOCAL_TEST = "1".equals(System.getenv(LOCAL_TEST_ENV));
    private static volatile boolean localOnly = true;

    static synchronized void restrictToDevice(boolean required) {
        if (current != null) throw new IllegalStateException("Already active");
        localOnly = required || LOCAL_TEST;
    }

    private static Path bundled;

    /** Called once by the package loader with the verified, already active native provider. */
    public static synchronized void bundledLibrary(Path library) {
        if (current != null || bundled != null || !library.isAbsolute())
            throw new IllegalStateException("Invalid provider path");
        bundled = library;
    }

    static boolean allowedPeer(java.net.InetAddress address, boolean local) {
        try {
            if (!(address instanceof java.net.Inet4Address)) return false;
            if (address.isLoopbackAddress()) return true;
            return address.isSiteLocalAddress() &&
                (!local || java.net.NetworkInterface.getByInetAddress(address) != null);
        } catch (java.net.SocketException failed) {
            return false;
        }
    }

    private static void trace(String milestone) {
        if (LOCAL_TEST) System.err.println("[Bedrock] " + milestone);
    }

    private static native boolean ready();
    // Linux only. The private descriptor is never passed to another plugin.
    private static synchronized native int createStartupKey(byte[] data);
    private static synchronized native boolean validStartupKey(int fd);
    private static synchronized native boolean closeStartupKey(int fd);
    private static native boolean reserve(int port, String id, String name, long most, long least);
    private static native void release(int port, String id);
    private static native boolean formsEnabled();
    private static native boolean hasFormSession(String nonce);
    private static native boolean formCurrent(String nonce, long ticket);
    private static native void dispatchForms();
    private static native void formResult(String nonce, long request, int choice);

    static boolean showForm(String nonce, long request, String title, String body, String[] buttons) {
        Identity server = current;
        return server != null && server.accepting && !server.stopping && server.forms != null
            && server.forms.show(nonce, request, title, body, buttons);
    }

    private final GeyserImpl core;
    private final DefaultEventLoopGroup localGroup = new DefaultEventLoopGroup(1, new DefaultThreadFactory("bedrock-local", true));
    private final NioEventLoopGroup loops = new NioEventLoopGroup(1, new DefaultThreadFactory("bedrock-loopback", true));
    private final DefaultChannelGroup connections = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true);
    private final HashMap<String, Pending> pending = new HashMap<>();
    private final WhitelistLookup lookup = new WhitelistLookup(Path.of("plugins/bedrock_identity"));
    private BedrockForms forms;
    private volatile boolean accepting;
    private volatile boolean stopping;
    private volatile Channel listener;
    private Path key;
    private int startupFd = -1;
    private Object keyId;
    private java.nio.channels.FileChannel keyHandle;

    private Identity(GeyserImpl core) {
        this.core = core;
    }

    static synchronized void install(GeyserImpl core) throws Exception {
        if (current != null) throw new IllegalStateException("Identity already active");
        if (!LOCAL_TEST && System.getenv(LOCAL_TEST_ENV) != null) {
            System.err.println("[Bedrock] Set CALCITE_BEDROCK_LOCAL_TEST to exactly 1 or unset it for LAN play.");
            throw new IOException("Invalid local test setting");
        }
        Path plugins = Path.of("plugins").toAbsolutePath().normalize();
        String library = System.getProperty("os.name").startsWith("Windows")
            ? "bedrock_identity.dll" : "bedrock_identity.so";
        Path nativeFile = bundled == null ? plugins.resolve(library) : bundled;
        if (!Files.isRegularFile(nativeFile, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing identity provider");

        System.load(nativeFile.toString());
        if (!ready()) throw new IllegalStateException("Identity provider not registered");

        Identity server = new Identity(core);
        current = server;

        server.createKey(plugins.resolve("bedrock_identity"));

        core.eventBus().subscribe(server, SessionLoginEvent.class, server::register);
        core.eventBus().subscribe(server, SessionDisconnectEvent.class, server::forget);
        if (LOCAL_TEST) core.eventBus().subscribe(server, org.geysermc.geyser.api.event.bedrock.SessionJoinEvent.class,
            event -> trace("Player entered the Java session"));

        server.listener = new ServerBootstrap().group(server.localGroup).channel(LocalServerChannel.class)
            .childHandler(new ChannelInitializer<LocalChannel>() {
                @Override protected void initChannel(LocalChannel ch) {
                    server.connections.add(ch);
                    ch.pipeline().addLast(server.new Login());
                }
            }).bind(LocalAddress.ANY).sync().channel();
        // ChannelGroup closes listeners first and closes late arrivals automatically.
        server.connections.add(server.listener);
    }

    static LocalAddress address() {
        Identity server = current;
        Channel socket = server == null ? null : server.listener;
        return socket != null && socket.isActive() && !server.stopping ? (LocalAddress) socket.localAddress() : null;
    }

    // The preflight check and Geyser each read the key by path. Linux must
    // never depend on a later shutdown callback to unlink key material.
    private void createKey(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.equals(dir.toRealPath())) {
            throw new IOException("Identity directory must be local");
        }
        String os = System.getProperty("os.name");
        boolean windows = os.startsWith("Windows");
        if (windows) {
            key = Files.createTempFile(dir, ".session-", ".pem");
            keyHandle = java.nio.channels.FileChannel.open(key, StandardOpenOption.WRITE,
                StandardOpenOption.DELETE_ON_CLOSE, com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE,
                LinkOption.NOFOLLOW_LINKS);
            var acl = Files.getFileAttributeView(key, java.nio.file.attribute.AclFileAttributeView.class,
                LinkOption.NOFOLLOW_LINKS);
            if (acl == null) throw new IOException("No private key permissions available");

            acl.setAcl(List.of(java.nio.file.attribute.AclEntry.newBuilder()
                .setType(java.nio.file.attribute.AclEntryType.ALLOW).setPrincipal(acl.getOwner())
                .setPermissions(java.nio.file.attribute.AclEntryPermission.values()).build()));
            keyId = Files.readAttributes(key, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        } else if (!os.equals("Linux")) {
            throw new IOException("Unsupported identity file platform");
        }

        byte[] data = new AesKeyProducer().produce().getEncoded();
        try {
            if (windows) {
                var bytes = ByteBuffer.wrap(data);
                while (bytes.hasRemaining()) keyHandle.write(bytes);
            } else {
                startupFd = createStartupKey(data);
                if (startupFd < 3) throw new IOException("Anonymous identity file unavailable");
            }
        } finally {
            Arrays.fill(data, (byte) 0);
        }
    }

    static synchronized Path keyPath() {
        Identity server = current;
        if (server == null) throw new IllegalStateException("Identity not initializing");
        if (server.startupFd >= 3) {
            if (!validStartupKey(server.startupFd)) throw new IllegalStateException("Anonymous identity file unavailable");
            return Path.of("/proc/self/fd/" + server.startupFd);
        }
        if (server.key == null || !Files.isRegularFile(server.key, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("Missing regular identity file");
        return server.key;
    }

    private void removeKey() throws IOException {
        if (startupFd >= 3) {
            int fd = startupFd;
            startupFd = -1;
            if (!closeStartupKey(fd)) throw new IOException("Cannot release anonymous identity file");
            return;
        }
        if (keyHandle != null) {
            keyHandle.close();
            keyHandle = null;
            key = null;
            return;
        }
        if (key == null || keyId == null || !Files.exists(key, LinkOption.NOFOLLOW_LINKS)) return;
        var attributes = Files.readAttributes(key, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !keyId.equals(attributes.fileKey())) {
            throw new IOException("Identity file was replaced");
        }
        Files.delete(key);
        key = null;
    }

    static synchronized void keyLoaded() throws IOException {
        if (current != null) current.removeKey();
    }

    // Binding the listener is only one step of startup. Publish it to new
    // sessions after the translator and its account policy are both ready.
    static synchronized void openAdmissions() throws IOException {
        Identity server = current;
        if (server == null || server.stopping || !ready() || !BedrockInbox.ready()
                || address() == null) throw new IOException("Identity unavailable");
        try {
            if (server.forms == null && formsEnabled()) {
                server.forms = new BedrockForms(server.loops.next(), Identity::dispatchForms,
                    Identity::formResult, Identity::hasFormSession, Identity::formCurrent);
                BedrockForms service = server.forms;
                server.core.eventBus().subscribe(server, org.geysermc.geyser.api.event.bedrock.SessionJoinEvent.class,
                    event -> {
                        if (server.accepting && !server.stopping && event.connection() instanceof GeyserSession player) {
                            service.joined(server.core, player);
                        }
                    });
                service.start();
            }
        } catch (RuntimeException | LinkageError unavailable) {
            if (server.forms != null) server.forms.close();
            server.forms = null;
            System.err.println("[Bedrock] Optional form service unavailable");
        }
        server.accepting = true;
    }

    static synchronized void closeAdmissions() {
        if (current != null) {
            current.accepting = false;
            if (current.forms != null) current.forms.close();
        }
    }

    static void close() throws IOException {
        Identity server;
        synchronized (Identity.class) {
            server = current;
            if (server == null) return;
            server.accepting = false;
            server.stopping = true;
            current = null;
        }
        server.lookup.close();
        if (server.forms != null) server.forms.close();
        try {
            try {
                server.core.eventBus().unregisterAll(server);
            } finally {
                closeTransport(server.connections, server.localGroup, server.loops);
            }
        } finally {
            synchronized (server) { server.pending.clear(); }
            server.removeKey();
        }
    }

    static void closeTransport(DefaultChannelGroup channels, EventLoopGroup local,
                               EventLoopGroup remote) throws IOException {
        // The native worker has 3.5 seconds for the entire shutdown, including Geyser.
        long deadline = System.nanoTime() + CLOSE_NS;
        var closed = channels.close();
        var localDone = local.shutdownGracefully(0, CLOSE_NS, TimeUnit.NANOSECONDS);
        var remoteDone = remote.shutdownGracefully(0, CLOSE_NS, TimeUnit.NANOSECONDS);

        // A shutdown callback must return before its own executor can terminate.
        if (GlobalEventExecutor.INSTANCE.inEventLoop()) return;
        for (var group : List.of(local, remote)) {
            for (var executor : group) if (executor.inEventLoop()) return;
        }
        for (var task : List.of(closed, localDone, remoteDone)) {
            long remaining = Math.max(0L, deadline - System.nanoTime());
            if (!task.awaitUninterruptibly(remaining, TimeUnit.NANOSECONDS)) {
                throw new IOException("Timed out closing Bedrock connections");
            }
            if (!task.isSuccess()) throw new IOException("Cannot close Bedrock connections", task.cause());
        }
    }

    // Either half can finish first. A stalled final write on the loopback
    // connection must not keep an old form or identity reader alive.
    static void releaseOnClose(Channel client, Channel backend, Runnable release) {
        var done = new java.util.concurrent.atomic.AtomicBoolean();
        ChannelFutureListener listener = ignored -> {
            if (done.compareAndSet(false, true)) release.run();
        };
        backend.closeFuture().addListener(listener);
        client.closeFuture().addListener(listener);
    }

    private record Pending(GeyserSession session, long created) {}
    private record Account(String name, long xuid, GeyserSession player, Channel client) {
        boolean current() {
            var downstream = player.getDownstream();
            return !player.isClosed() && !player.getUpstream().isClosed() && client.isActive() &&
                downstream != null && !downstream.isClosed() && downstream.getSession().getChannel() == client &&
                !BedrockInbox.retired(client);
        }
    }

    private synchronized void register(SessionLoginEvent event) {
        if (event.isCancelled()) return;
        if (accepting && !stopping && ready() && BedrockInbox.ready() && event.remoteServer().authType() == AuthType.FLOODGATE &&
            event.connection() instanceof GeyserSession player && !player.isClosed() && player.getAuthData() != null) {
            trace("Translator reported authenticated login");
            if (player.getSocketAddress() == null || !allowedPeer(player.getSocketAddress().getAddress(), localOnly)) {
                trace("Declined nonlocal client");
                event.setCancelled(true, localOnly ? "This computer only" : "Private LAN only");
                return;
            }
            String account = player.xuid();
            if (validXuid(account)) {
                long now = System.nanoTime();
                pending.values().removeIf(slot -> now - slot.created() >= PENDING_NS || slot.session().isClosed());
                if (pending.size() < 256 && pending.putIfAbsent(account, new Pending(player, now)) == null) return;
            }
        }
        event.setCancelled(true, "Bedrock identity unavailable");
    }

    private synchronized void forget(SessionDisconnectEvent event) {
        trace("Translator session closed");
        pending.values().removeIf(slot -> slot.session() == event.connection());
        // The disconnect event precedes channel close. A login that consumed its
        // pending entry may still be waiting for a loopback connection.
        if (event.connection() instanceof GeyserSession player) {
            var downstream = player.getDownstream();
            if (downstream != null && downstream.getSession().getChannel() instanceof LocalChannel channel) {
                BedrockInbox.retire(channel);
            }
        }
    }

    static boolean validXuid(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) return false;
        try { return Long.parseLong(value) > 0; } catch (NumberFormatException ignored) { return false; }
    }

    // Printable, unique outside the Java username namespace. Reserve the '-'
    // branch for names which cannot be mapped reversibly in 15 characters.
    static String javaName(String gamertag, long xuid) {
        if (gamertag.matches("[A-Za-z0-9 ]{1,15}")) return "." + gamertag.replace(' ', '_');
        return ".-" + Long.toString(xuid, 36);
    }

    private synchronized CompletableFuture<Account> consume(Channel source, BedrockData data, String hello) {
        if (!accepting || stopping || data.getDataLength() != BedrockData.EXPECTED_LENGTH || data.isFromProxy() ||
            data.hasPlayerLink() || !validXuid(data.getXuid()) || data.getSubscribeId() != -1) return null;
        Pending slot = pending.get(data.getXuid());
        if (slot == null || System.nanoTime() - slot.created() >= PENDING_NS) return null;
        GeyserSession player = slot.session();
        if (player.isClosed() || player.getDownstream() == null || !data.getXuid().equals(player.xuid()) ||
            !data.getUsername().equals(player.bedrockUsername()) ||
            !hello.equals(player.bedrockUsername().replace(' ', '_'))) return null;
        Channel client = player.getDownstream().getSession().getChannel();
        if (!(client instanceof LocalChannel) || !client.isActive() ||
            !client.localAddress().equals(source.remoteAddress()) ||
            !source.localAddress().equals(client.remoteAddress())) return null;
        trace("Matched the in-process identity channel");
        pending.remove(data.getXuid());
        long xuid = Long.parseLong(data.getXuid());
        Account account = new Account(javaName(data.getUsername(), xuid), xuid, player, client);
        var session = player.getDownstream().getSession();
        // Register on the client I/O loop before a backend connection can
        // supply a response. Neither loop waits on the other.
        return CompletableFuture.supplyAsync(() -> {
            if (!accepting || stopping || player.isClosed() || player.getDownstream() == null ||
                player.getDownstream().getSession() != session ||
                !BedrockInbox.attach(session, client, account.name(), account.xuid())) return null;
            return account;
        }, client.eventLoop());
    }

    /** Read the length without advancing until the complete frame is available. */
    static ByteBuf loginFrame(ByteBuf input) throws IOException {
        int pos = input.readerIndex(), count = 0;
        for (int i = 0; i < 3; ++i) {
            if (pos + i >= input.writerIndex()) return null;
            int b = input.getUnsignedByte(pos + i);
            count |= (b & 127) << (i * 7);
            if (count > MAX_LOGIN) throw new IOException("Login frame too large");
            if (b < 128) {
                if (count < 1 || (i > 0 && b == 0)) throw new IOException("Invalid login length");
                if (input.readableBytes() < i + 1 + count) return null;
                input.skipBytes(i + 1);
                ByteBuf frame = input.readSlice(count);
                if (frame.readUnsignedByte() != 0) throw new IOException("Unexpected login packet");
                return frame;
            }
        }
        throw new IOException("Bad login length");
    }

    static void append(ByteBuf wire, MinecraftPacket packet) {
        ByteBuf part = wire.alloc().buffer(96, MAX_LOGIN);
        try {
            part.writeByte(0);
            packet.serialize(part);
            MinecraftTypes.writeVarInt(wire, part.readableBytes());
            wire.writeBytes(part);
        } finally {
            part.release();
        }
    }

    private final class Login extends ByteToMessageDecoder {
        private ClientIntentionPacket intention;
        private BedrockData credentials;
        private boolean connecting;
        private boolean attached;
        private io.netty.util.concurrent.ScheduledFuture<?> timer;

        @Override public void channelActive(ChannelHandlerContext ctx) {
            trace("In-process channel active");
            timer = ctx.executor().schedule((Runnable) ctx::close, 10, TimeUnit.SECONDS);
            ctx.fireChannelActive();
        }

        @Override protected void decode(ChannelHandlerContext ctx, ByteBuf input, List<Object> out) throws Exception {
            if (!ctx.channel().isActive()) { input.skipBytes(input.readableBytes()); return; }
            if (connecting) throw new IOException("Early game traffic");
            ByteBuf part = loginFrame(input);
            if (part == null) return;
            if (intention == null) {
                ClientIntentionPacket request = new ClientIntentionPacket(part);
                String host = request.getHostname();
                int separator = host.indexOf('\0');
                if (part.isReadable() || request.getProtocolVersion() != 779 || request.getIntent() != HandshakeIntent.LOGIN ||
                    separator < 1 || separator == host.length() - 1 || host.lastIndexOf('\0') != separator) {
                    throw new IOException("Invalid bridge handshake");
                }
                byte[] plain = core.getCipher().decryptFromString(host.substring(separator + 1));
                try {
                    credentials = BedrockData.fromString(new String(plain, StandardCharsets.UTF_8));
                } finally {
                    Arrays.fill(plain, (byte) 0);
                }
                intention = request.withHostname("localhost").withPort(core.getBootstrap().getServerPort());
                return;
            }

            ServerboundHelloPacket login = new ServerboundHelloPacket(part);
            if (part.isReadable() || input.isReadable()) throw new IOException("Trailing login data");
            var guarded = consume(ctx.channel(), credentials, login.getUsername());
            credentials = null;
            if (guarded == null) throw new IOException("No matching live session");
            connecting = true;
            Channel local = ctx.channel();
            local.config().setAutoRead(false);
            guarded.whenCompleteAsync((account, failure) -> {
                if (failure != null || account == null || !local.isActive() || !accepting || stopping ||
                    !account.current()) {
                    local.close();
                    return;
                }
                try {
                    openBackend(ctx, account);
                } catch (RuntimeException | LinkageError error) {
                    local.close();
                    connectionFailed();
                }
            }, local.eventLoop());
        }

        private void openBackend(ChannelHandlerContext ctx, Account account) {
            Channel local = ctx.channel();
            ChannelFuture connect = new io.netty.bootstrap.Bootstrap()
                .group(loops).channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 4000)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.AUTO_READ, false)
                .handler(new Pipe(local))
                .connect(new InetSocketAddress("127.0.0.1", intention.getPort()));
            Channel backend = connect.channel();
            connections.add(backend);
            local.closeFuture().addListener(done -> {
                if (!attached) backend.close();
            });
            connect.addListener((ChannelFuture f) -> local.eventLoop().execute(() -> {
                if (!f.isSuccess() || !backend.isActive() || !local.isActive() || !accepting || stopping ||
                    !account.current()) {
                    backend.close();
                    local.close();
                    return;
                }
                try {
                    int port = ((InetSocketAddress) backend.localAddress()).getPort();
                    UUID id = UUID.randomUUID();
                    if (!reserve(port, id.toString(), account.name(), 0, account.xuid())) {
                        throw new IOException("Cannot register verified account");
                    }
                    releaseOnClose(account.client(), backend, () -> release(port, id.toString()));
                    if (!account.current() || !backend.isActive()) {
                        backend.close();
                        local.close();
                        return;
                    }
                    trace("Registered one-use login on local Java socket");
                    try {
                        lookup.verified(account.player().bedrockUsername(), account.xuid(), account.name());
                    } catch (RuntimeException unavailable) {
                        // The operator's optional profile lookup cannot decide admission.
                    }
                    if (forms != null) {
                        try {
                            forms.prepare(id.toString(), account.player(), account.client(), backend, account.xuid());
                        } catch (RuntimeException | LinkageError unavailable) {
                            // The optional service must never prevent a verified login.
                            forms.close();
                        }
                    }
                    ByteBuf start = backend.alloc().buffer(96);
                    try {
                        append(start, intention);
                        append(start, new ServerboundHelloPacket(account.name(), id));
                    } catch (RuntimeException e) {
                        start.release();
                        throw e;
                    }
                    backend.writeAndFlush(start).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                    timer.cancel(false);
                    ctx.pipeline().replace(this, "game", new Pipe(backend));
                    attached = true;
                    Pipe.syncRead(local, backend);
                    Pipe.syncRead(backend, local);
                } catch (Exception | LinkageError failure) {
                    backend.close();
                    local.close();
                    connectionFailed();
                }
            }));
        }

        @Override protected void handlerRemoved0(ChannelHandlerContext ctx) {
            if (timer != null) timer.cancel(false);
        }

        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
            ctx.close();
            System.err.println(intention == null
                ? "[Bedrock] Could not verify the local translator handshake."
                : "[Bedrock] Could not match a verified Bedrock session.");
        }
    }

    private static void connectionFailed() {
        System.err.println("[Bedrock] Could not open the Java connection. Check the local listener and identity plugin.");
    }

    /** Preserve framing and compression verbatim across the local and TCP transports. */
    private static final class Pipe extends ChannelInboundHandlerAdapter {
        private final Channel peer;
        Pipe(Channel peer) { this.peer = peer; }

        @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
            if (!peer.isActive()) {
                io.netty.util.ReferenceCountUtil.release(message);
                ctx.close();
                return;
            }
            peer.write(message).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            if (!peer.isWritable()) syncRead(ctx.channel(), peer);
        }
        @Override public void channelReadComplete(ChannelHandlerContext ctx) { peer.flush(); }
        // Recheck writability on the reader's event loop, avoiding a stale
        // pause request racing a resume from the other transport.
        static void syncRead(Channel reader, Channel writer) {
            if (!reader.isActive()) return;
            if (!reader.eventLoop().inEventLoop()) {
                reader.eventLoop().execute(() -> syncRead(reader, writer));
                return;
            }
            if (reader.pipeline().get(Pipe.class) != null) {
                reader.config().setAutoRead(writer.isActive() && writer.isWritable());
            }
        }
        @Override public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            syncRead(peer, ctx.channel());
        }
        @Override public void channelInactive(ChannelHandlerContext ctx) {
            if (peer.isActive()) {
                peer.writeAndFlush(io.netty.buffer.Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            } else {
                peer.close();
            }
        }
        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable error) { ctx.close(); }
    }
}
