package org.calcite.bedrock;

import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.util.AttributeKey;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import org.geysermc.cumulus.form.SimpleForm;
import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.session.GeyserSession;
import org.geysermc.mcprotocollib.protocol.data.ProtocolState;

/** Optional simple forms for a single running bridge. No user-supplied JSON. */
final class BedrockForms implements AutoCloseable {
    private static final int CLOSED = -2, PENDING = -1;
    private static final int MAX_SESSIONS = 256;
    private static final AttributeKey<Join> JOIN = AttributeKey.valueOf(BedrockForms.class, "join");

    interface Tickets {
        boolean current(String nonce, long ticket);
    }

    interface Results {
        void accept(String nonce, long request, int choice);
    }

    interface Viewer {
        void execute(Runnable action);
        boolean current();
        boolean idle();
        boolean send(SimpleForm form);
    }

    // The caller matched this LocalChannel to the authenticated session before
    // reserving the nonce. Never look up a later connection by account or name.
    private record Player(GeyserImpl core, GeyserSession player, Channel client,
                          Channel backend, UUID expected) implements Viewer {
        public void execute(Runnable action) { player.executeInEventLoop(action); }

        public boolean current() {
            var downstream = player.getDownstream();
            return !player.isClosed() && player.isLoggedIn() && player.isSpawned()
                && !player.getUpstream().isClosed() && player.getUpstream().isInitialized()
                && client.isActive() && backend.isActive() && downstream != null && !downstream.isClosed()
                && downstream.getSession().getChannel() == client
                && downstream.isState(ProtocolState.GAME)
                && downstream.getSession().getPacketProtocol().getOutboundState() == ProtocolState.GAME
                && expected.equals(player.javaUuid())
                && core.connectionByUuid(expected) == player;
        }

        public boolean idle() {
            return !player.hasFormOpen() && player.getDialogManager().open() == null
                && player.getInventoryHolder() == null && !player.isClosingInventory();
        }

        public boolean send(SimpleForm form) {
            // GeyserSession.sendForm explicitly closes dialogs and containers.
            // Use the pinned session's normal cache without those side effects.
            player.getFormCache().showForm(form);
            return true;
        }
    }

    private record Join(String nonce, GeyserSession player, Channel backend, long account) {}
    private record Request(Viewer viewer, long ticket, AtomicInteger answer) {}

    private final ConcurrentHashMap<String, Viewer> viewers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Request> requests = new ConcurrentHashMap<>();
    private final EventLoop worker;
    private final Runnable dispatch;
    private final Results results;
    private final Predicate<String> admitted;
    private final Tickets tickets;
    private volatile boolean closed;
    private ScheduledFuture<?> pump;

    BedrockForms(EventLoop worker, Runnable dispatch, Results results,
                 Predicate<String> admitted, Tickets tickets) {
        this.worker = worker;
        this.dispatch = dispatch;
        this.results = results;
        this.admitted = admitted;
        this.tickets = tickets;
    }

    synchronized void start() {
        if (!closed && pump == null) {
            pump = worker.scheduleWithFixedDelay(this::poll, 50, 50, TimeUnit.MILLISECONDS);
        }
    }

    // Authentication can finish out of reservation order. Carry the nonce on
    // the original channel until join instead of allocating a UI slot early.
    void prepare(String nonce, GeyserSession player, Channel client, Channel backend, long account) {
        if (!closed) client.attr(JOIN).setIfAbsent(new Join(nonce, player, backend, account));
    }

    void joined(GeyserImpl core, GeyserSession player) {
        try {
            if (closed || player.getDownstream() == null) return;
            Channel client = player.getDownstream().getSession().getChannel();
            if (client == null || !client.hasAttr(JOIN)) return;
            Join join = client.attr(JOIN).getAndSet(null);
            if (join == null || join.player() != player || !client.isActive() || !join.backend().isActive()) return;
            var viewer = new Player(core, player, client, join.backend(), new UUID(0, join.account()));
            if (attach(join.nonce(), viewer)) {
                join.backend().closeFuture().addListener(done -> detach(join.nonce(), viewer));
                client.closeFuture().addListener(done -> detach(join.nonce(), viewer));
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Losing UI support must not interrupt a player's login.
            close();
        }
    }

    synchronized boolean attach(String nonce, Viewer viewer) {
        return !closed && viewers.size() < MAX_SESSIONS && admitted.test(nonce)
            && viewers.putIfAbsent(nonce, viewer) == null;
    }

    void detach(String nonce, Viewer viewer) {
        viewers.remove(nonce, viewer);
    }

    static boolean validText(String text, boolean body) {
        int max = body ? 512 : 64;
        if (text == null || (!body && text.isEmpty()) || text.length() > max) return false;
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            if ((Character.isISOControl(c) && !(body && c == '\n')) || c == 0xa7 ||
                (c >= 0xd800 && c <= 0xdfff) || c == 0x061c || c == 0x200e || c == 0x200f ||
                (c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069)) return false;
            i += Character.charCount(c);
        }
        return text.getBytes(StandardCharsets.UTF_8).length <= max;
    }

    // Called only by the JNI drain below. Acceptance means queued, never shown.
    boolean show(String nonce, long ticket, String title, String body, String[] buttons) {
        if (closed || !worker.inEventLoop() || nonce == null || ticket <= 0 ||
            buttons == null || buttons.length < 1 || buttons.length > 8 ||
            !validText(title, false) || !validText(body, true)) return false;
        Viewer viewer = viewers.get(nonce);
        if (viewer == null) return false;
        String[] labels = buttons.clone();
        for (String label : labels) if (!validText(label, false)) return false;
        if (!tickets.current(nonce, ticket)) return false;
        Request prior = requests.get(nonce);
        if (prior != null) {
            if (active(nonce, prior)) return false;
            requests.remove(nonce, prior);
        }
        if (requests.size() >= MAX_SESSIONS) return false;
        var request = new Request(viewer, ticket, new AtomicInteger(PENDING));
        if (requests.putIfAbsent(nonce, request) != null) return false;
        try {
            viewer.execute(() -> deliver(nonce, request, title, body, labels));
            return true;
        } catch (RuntimeException | LinkageError failed) {
            requests.remove(nonce, request);
            return false;
        }
    }

    private boolean active(String nonce, Request request) {
        return !closed && requests.get(nonce) == request && viewers.get(nonce) == request.viewer()
            && tickets.current(nonce, request.ticket());
    }

    // Only the player's tick loop can inspect the UI or send a form. A late
    // reply writes to its own retired request and cannot finish the next one.
    private void deliver(String nonce, Request request, String title, String body, String[] labels) {
        try {
            Viewer viewer = request.viewer();
            if (active(nonce, request) && viewer.current() && viewer.idle()) {
                var builder = SimpleForm.builder().title(title).content(body);
                for (String label : labels) builder.button(label);
                int count = labels.length;
                SimpleForm form = builder
                    .validResultHandler(reply -> {
                        int index = reply.clickedButtonId();
                        boolean ok = false;
                        try {
                            ok = index >= 0 && index < count && active(nonce, request) && viewer.current();
                        } catch (RuntimeException | LinkageError ignored) {}
                        request.answer().compareAndSet(PENDING, ok ? index : CLOSED);
                    })
                    // This preview skips the Runnable overload for invalid selections.
                    .closedOrInvalidResultHandler(result -> request.answer().compareAndSet(PENDING, CLOSED))
                    .build();
                // The native deadline starts at commit, before dispatch or
                // either event loop. Recheck it immediately before sending.
                if (viewer.current() && viewer.idle() && active(nonce, request) && viewer.send(form)) return;
            }
        } catch (RuntimeException | LinkageError ignored) {}
        request.answer().compareAndSet(PENDING, CLOSED);
    }

    // Only this bridge worker drains the queue and delivers results to JNI.
    // Dropping an expired request never calls Geyser's global closeForm().
    private synchronized void poll() {
        if (closed) return;
        try {
            requests.forEach((nonce, request) -> {
                int result = active(nonce, request) ? request.answer().get() : CLOSED;
                if (result != PENDING && requests.remove(nonce, request)) {
                    results.accept(nonce, request.ticket(), result);
                }
            });
            dispatch.run();
        } catch (RuntimeException | LinkageError failure) {
            close();
            System.err.println("[Bedrock] Optional form service stopped");
        }
    }

    @Override public synchronized void close() {
        closed = true;
        if (pump != null) pump.cancel(false);
        requests.clear();
        viewers.clear();
    }
}
