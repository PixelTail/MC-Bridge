package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WsFrames.Frame;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Authenticated private bridge supporting both persistent full-duplex WebSocket JSON-RPC (/v2/ws)
 * and stateless HTTP v2/v1 endpoints without opening public ports or requiring RCON.
 */
public final class WhitelistHttp implements AutoCloseable {
    public static final Pattern OWNER = Pattern.compile("[A-Za-z0-9_-]{16,128}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    private static final Pattern IDENTITY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_HEADER_BYTES = 8192;
    private static final int MAX_BODY_BYTES = 16384;
    private static final int MAX_CONNECTIONS = 32;
    private static final int MAX_LEASES = 128;
    private static final long LEASE_MILLIS = 15_000;

    public static final class Change {
        private final UUID uuid;
        private final String name;
        private final boolean present;
        private final String owner;
        private final boolean adopt;

        public Change(UUID uuid, String name, boolean present, String owner, boolean adopt) {
            this.uuid = uuid;
            this.name = name;
            this.present = present;
            this.owner = owner;
            this.adopt = adopt;
        }

        public UUID uuid() { return uuid; }
        public String name() { return name; }
        public boolean present() { return present; }
        public String owner() { return owner; }
        public boolean adopt() { return adopt; }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof Change)) return false;
            Change other = (Change) value;
            return Objects.equals(uuid, other.uuid)
                    && Objects.equals(name, other.name)
                    && present == other.present
                    && Objects.equals(owner, other.owner)
                    && adopt == other.adopt;
        }

        @Override
        public int hashCode() {
            return Objects.hash(uuid, name, present, owner, adopt);
        }
    }

    /** Read the loader's selected properties file without following a replacement link. */
    public static Properties readServerProperties(Path path) throws IOException {
        final int limit = 4 * 1024 * 1024;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > limit) {
            throw new IOException("Expected a regular server properties file.");
        }
        byte[] bytes;
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = BridgeCompat.readUpTo(in, limit + 1);
        }
        if (bytes.length > limit) {
            throw new IOException("Server properties file too large.");
        }
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        Properties result = new Properties();
        try {
            result.load(new StringReader(text));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Malformed server properties file.");
        }
        return result;
    }

    /** Opaque, loader-native identities. Never serialize either reference. */
    public static final class ClaimTarget {
        private final Object player;
        private final Object entry;

        public ClaimTarget(Object player, Object entry) {
            this.player = player;
            this.entry = entry;
        }

        public Object player() { return player; }
        public Object entry() { return entry; }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof ClaimTarget)) return false;
            ClaimTarget other = (ClaimTarget) value;
            return Objects.equals(player, other.player)
                    && Objects.equals(entry, other.entry);
        }

        @Override
        public int hashCode() {
            return Objects.hash(player, entry);
        }
    }

    public enum ClaimState { OWNED, MANUAL, OTHER, MISSING, CHANGED }

    public interface Backend {
        String version();

        default String loader() {
            return "minecraft";
        }

        boolean whitelistEnabled();

        JsonArray entries();

        JsonObject apply(Change change);

        /**
         * Perform the leased whitelist mutation on this game task. A region-thread
         * adapter may return a pending receipt for the associated disconnect only.
         * Check active and the original player session before disconnecting.
         * A scheduled task alone is not evidence that the player was kicked.
         */
        default CompletionStage<JsonObject> applyAsync(Change change, BooleanSupplier active) {
            return CompletableFuture.completedFuture(apply(change));
        }

        /** Fixed adapter capabilities, captured before accepting the first socket. */
        default boolean supportsUuidKick() { return true; }
        default boolean supportsCommands() { return true; }
        default boolean supportsWhitelistApply() { return true; }
        default boolean supportsPlayerStats() { return true; }
        default boolean supportsBindingCommand() { return false; }
        default boolean bindingExempt(ClaimTarget target) { return true; }

        /** Current login identity, including players outside the manual whitelist. */
        default Object bindingPlayer(UUID id, String name) throws IOException {
            ClaimTarget target = claimTarget(id, name);
            return target == null ? null : target.player();
        }

        default boolean supportsWhitelistEnable() {
            return false;
        }

        default boolean supportsWhitelistConvert() {
            return false;
        }

        default boolean supportsWhitelistRelease() {
            return false;
        }

        /** Pure read. The ordinary entries() may repair a missing file or prune stale ownership. */
        default JsonArray previewEntries() throws IOException {
            throw new UnsupportedOperationException();
        }

        /** Enable only. Never change the list, run commands or disconnect players. */
        default boolean enableWhitelist() throws IOException {
            throw new UnsupportedOperationException();
        }

        /** Resolve a verified online player and an exact, still manual whitelist entry. */
        default ClaimTarget claimTarget(UUID id, String name) throws IOException {
            return null;
        }

        default void promptClaim(ClaimTarget target, String message) throws IOException {
            throw new UnsupportedOperationException();
        }

        /**
         * Called on the sending thread. Region-thread adapters must override this
         * with a safe check of the current player, enabled list and manual entry.
         */
        default boolean promptTargetCurrent(UUID id, String name, ClaimTarget expected) throws IOException {
            ClaimTarget current = whitelistEnabled() ? claimTarget(id, name) : null;
            return current != null && expected.player() == current.player() && expected.entry() == current.entry();
        }

        /**
         * A deferred sender must check active immediately before sending and
         * complete only after delivery was attempted on the correct player thread.
         * Never wait here. The connection worker owns the overall timeout.
         */
        default CompletionStage<Boolean> promptClaimAsync(ClaimTarget target, String message, BooleanSupplier active)
                throws IOException {
            if (!active.getAsBoolean()) {
                return CompletableFuture.completedFuture(false);
            }
            promptClaim(target, message);
            return CompletableFuture.completedFuture(true);
        }

        /** Compare both native references by identity before writing only the sidecar. */
        default boolean convertClaim(UUID id, String name, String owner, ClaimTarget target) throws IOException {
            throw new UnsupportedOperationException();
        }

        /** Read-only, including when checking an earlier request with an unknown outcome. */
        default ClaimState checkClaim(UUID id, String name, String owner) throws IOException {
            throw new UnsupportedOperationException();
        }

        /** Release an exact match to manual management without touching the native entry. */
        default boolean releaseClaim(UUID id, String name, String owner) throws IOException {
            throw new UnsupportedOperationException();
        }

        default JsonObject status() {
            JsonObject info = new JsonObject();
            info.addProperty("version", version());
            info.addProperty("loader", loader());
            info.addProperty("whitelist_enabled", whitelistEnabled());
            info.addProperty("online_count", 0);
            info.addProperty("max_players", 0);
            info.add("players", new JsonArray());
            return info;
        }

        default JsonObject executeCommand(String command, String actor) {
            JsonObject res = new JsonObject();
            res.addProperty("ok", false);
            res.addProperty("blocked", true);
            res.addProperty("output", "");
            res.addProperty("detail", "Command execution is not implemented by this backend.");
            return res;
        }
    }

    private final ServerSocket serverSocket;
    private final ExecutorService connections;
    private final ScheduledExecutorService heartbeatScheduler;
    private final Set<WsSession> wsClients = ConcurrentHashMap.newKeySet();
    private final Map<Socket, Long> sockets = new ConcurrentHashMap<>();
    private final BridgeTelemetry telemetry;
    private final WhitelistClaims claims;
    private final String version;
    private final String loader;
    private final Set<Future<?>> gameTasks = ConcurrentHashMap.newKeySet();
    private final Executor gameThread;
    private final Backend backend;
    private final boolean commandsEnabled;
    private final boolean uuidKick;
    private final boolean whitelistApply;
    private final boolean playerStats;
    private final CommandPolicy commandPolicy;
    private final String identity;
    private final byte[] authorization;
    private static final class Lease {
        private final long expires;
        private final WsSession client;

        private Lease(long expires, WsSession client) {
            this.expires = expires;
            this.client = client;
        }

        long expires() { return expires; }
        WsSession client() { return client; }
    }
    private final Map<String, Lease> leases = new HashMap<>();
    private volatile boolean closed = false;

    public WhitelistHttp(int port, String identity, String token, Executor gameThread, Backend backend)
            throws IOException {
        this("127.0.0.1", port, identity, token, false, CommandPolicy.defaults(), gameThread, backend);
    }

    public WhitelistHttp(
            String bindHost,
            int port,
            String identity,
            String token,
            boolean allowPublicBind,
            CommandPolicy commandPolicy,
            Executor gameThread,
            Backend backend) throws IOException {
        this(bindHost, port, identity, token, allowPublicBind, commandPolicy, gameThread, backend, null);
    }

    public WhitelistHttp(
            String bindHost,
            int port,
            String identity,
            String token,
            boolean allowPublicBind,
            CommandPolicy commandPolicy,
            Executor gameThread,
            Backend backend,
            BridgeTelemetry telemetry) throws IOException {
        if (port < 1 || port > 65535 || identity == null || token == null
                || !IDENTITY.matcher(identity).matches() || !TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("Invalid whitelist bridge port, identity or token.");
        }
        InetAddress bindAddr = validateBindAddress(bindHost == null || bindHost.codePoints().allMatch(Character::isWhitespace) ? "127.0.0.1" : bindHost.trim(),
                allowPublicBind);
        this.identity = identity;
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        this.commandPolicy = commandPolicy == null ? CommandPolicy.defaults() : commandPolicy;
        this.gameThread = gameThread;
        this.backend = backend;
        this.commandsEnabled = backend.supportsCommands();
        this.uuidKick = commandsEnabled && backend.supportsUuidKick();
        this.whitelistApply = backend.supportsWhitelistApply();
        this.playerStats = backend.supportsPlayerStats();

        this.telemetry = telemetry;
        this.claims = new WhitelistClaims(backend, telemetry);
        // Read immutable metadata once while the loader is on the server thread.
        this.version = backend.version();
        this.loader = backend.loader();

        // At most one reader and one writer for each admitted socket. There is no
        // queue of unauthenticated requests or per-socket resident writer thread.
        this.connections = new ThreadPoolExecutor(0, MAX_CONNECTIONS * 2, 30L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), task -> {
                    Thread thread = new Thread(task, "PixelTail-Bridge-Conn");
                    thread.setDaemon(true);
                    return thread;
                });
        this.heartbeatScheduler = Executors.newScheduledThreadPool(2, task -> {
            Thread thread = new Thread(task, "PixelTail-Bridge-Heartbeat");
            thread.setDaemon(true);
            return thread;
        });
        this.serverSocket = new ServerSocket();
        boolean attached = false;
        try {
            serverSocket.setReuseAddress(true);
            // A bind conflict must not overwrite another instance's exit marker.
            serverSocket.bind(new InetSocketAddress(bindAddr, port), MAX_CONNECTIONS);
            if (telemetry != null) {
                List<String> features = new ArrayList<>();
                if (playerStats) features.add("players.stats");
                features.add("player_event");
                features.add("server_event");
                features.add("tps_1m");
                features.add("whitelist.lease");
                if (uuidKick) features.add("command.kick_uuid");
                features.addAll(claims.features());
                telemetry.start(identity, this::broadcast, features);
                attached = true;
            }
            heartbeatScheduler.scheduleAtFixedRate(this::broadcastHeartbeat, 15, 15, TimeUnit.SECONDS);
            heartbeatScheduler.scheduleWithFixedDelay(this::maintain, 1, 1, TimeUnit.SECONDS);
            Thread acceptor = new Thread(this::acceptLoop, "PixelTail-Bridge-Accept");
            acceptor.setDaemon(true);
            acceptor.start();
        } catch (IOException | RuntimeException failure) {
            if (attached) {
                telemetry.finish(false);
            }
            heartbeatScheduler.shutdownNow();
            connections.shutdownNow();
            serverSocket.close();
            throw failure;
        }
    }

    public String boundAddress() {
        return serverSocket.getInetAddress().getHostAddress() + ":" + serverSocket.getLocalPort();
    }

    /** The loader owns the reply's player-thread handoff and final session check. */
    public void requestBinding(UUID id, String name, Object player, String action, Consumer<String> reply) {
        claims.requests.request(id, name, player, action, reply, gameThread, wsClients);
    }

    private void maintain() {
        if (closed) {
            return;
        }
        if (telemetry != null) {
            telemetry.checkProgress();
        }
        claims.expire();
        long now = System.nanoTime();
        for (WsSession client : wsClients) {
            client.maintain(now);
        }
        // SO_TIMEOUT alone does not bound a peer trickling in an incomplete HTTP request.
        sockets.forEach((socket, started) -> {
            if (started != 0 && now - started >= TimeUnit.SECONDS.toNanos(15)) {
                closeSocket(socket);
            }
        });
    }

    private static InetAddress validateBindAddress(String host, boolean allowPublicBind) throws IOException {
        InetAddress addr = InetAddress.getByName(host);
        if (allowPublicBind) {
            return addr;
        }
        if (addr.isAnyLocalAddress()) {
            throw new IllegalArgumentException(
                    "Refusing to bind 0.0.0.0/:: wildcard address; specify 127.0.0.1 or a specific private LAN IP.");
        }
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress()) {
            return addr;
        }
        if (addr instanceof Inet4Address) {
            byte[] octets = addr.getAddress();
            int first = octets[0] & 0xFF;
            int second = octets[1] & 0xFF;
            // Allow RFC 6598 CGNAT / Tailscale range 100.64.0.0/10 when explicitly configured.
            if (first == 100 && second >= 64 && second <= 127) {
                return addr;
            }
        }
        throw new IllegalArgumentException(
                "Bind address must be loopback (127.0.0.1) or a private LAN IP (10.x / 172.16-31.x / 192.168.x).");
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed or disconnected.
        }
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket socket = serverSocket.accept();
                if (closed || sockets.size() >= MAX_CONNECTIONS) {
                    closeSocket(socket);
                    continue;
                }
                sockets.put(socket, System.nanoTime());
                try {
                    connections.execute(() -> handleSocket(socket));
                } catch (RejectedExecutionException full) {
                    sockets.remove(socket);
                    closeSocket(socket);
                }
            } catch (IOException failure) {
                if (!closed) {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private void handleSocket(Socket socket) {
        try (Socket active = socket) {
            if (closed) {
                return;
            }
            active.setTcpNoDelay(true);
            socket.setSoTimeout(15_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            HttpHead head = readHttpHead(in);
            if (head == null) {
                return;
            }
            String credentials = head.headers.get("authorization");
            if (credentials == null || !MessageDigest.isEqual(
                    authorization, credentials.getBytes(StandardCharsets.UTF_8))) {
                writeHttpResponse(out, 401, new JsonObject());
                return;
            }
            if (!identity.equals(head.headers.get("x-pixeltail-server"))) {
                writeHttpResponse(out, 409, new JsonObject());
                return;
            }
            if (head.path.contains("?")) {
                writeHttpResponse(out, 400, new JsonObject());
                return;
            }
            if (closed || (telemetry != null && (!telemetry.awaitReady() || telemetry.ending()))) {
                writeHttpResponse(out, 503, new JsonObject());
                return;
            }

            if ("GET".equals(head.method) && "/v2/ws".equals(head.path)
                    && "websocket".equalsIgnoreCase(head.headers.getOrDefault("upgrade", ""))
                    && head.headers.containsKey("sec-websocket-key")) {
                upgradeWebSocket(socket, in, out, head.headers.get("sec-websocket-key"));
            } else {
                handleHttpRequest(head, in, out);
            }
        } catch (IOException | RuntimeException ignored) {
            // Isolate a broken transport or malformed request from other clients.
        } finally {
            sockets.remove(socket);
        }
    }

    private void handleHttpRequest(HttpHead head, InputStream in, OutputStream out) throws IOException {
        int contentLength = 0;
        if (head.headers.containsKey("content-length")) {
            try {
                contentLength = Integer.parseInt(head.headers.get("content-length").trim());
            } catch (NumberFormatException badLength) {
                writeHttpResponse(out, 400, new JsonObject());
                return;
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                writeHttpResponse(out, 413, new JsonObject());
                return;
            }
        }
        byte[] body = contentLength > 0 ? BridgeCompat.readUpTo(in, contentLength) : new byte[0];
        if (body.length != contentLength) {
            writeHttpResponse(out, 400, new JsonObject());
            return;
        }

        if ("GET".equals(head.method) && "/v1/lease".equals(head.path)) {
            JsonObject lease = issueLease(null);
            writeHttpResponse(out, lease == null ? 503 : 200, lease == null ? new JsonObject() : lease);
        } else if ("GET".equals(head.method) && ("/v1/health".equals(head.path) || "/v1/whitelist".equals(head.path))) {
            boolean includeEntries = "/v1/whitelist".equals(head.path);
            try {
                JsonObject state = onGameThread(() -> buildSnapshot(includeEntries, false));
                writeHttpResponse(out, 200, state);
            } catch (Exception failure) {
                writeHttpResponse(out, 503, new JsonObject());
            }
        } else if ("GET".equals(head.method) && "/v2/status".equals(head.path)) {
            try {
                JsonObject state = onGameThread(() -> buildSnapshot(true, true));
                writeHttpResponse(out, 200, state);
            } catch (Exception failure) {
                writeHttpResponse(out, 503, new JsonObject());
            }
        } else if ("POST".equals(head.method) && "/v2/players/stats".equals(head.path) && telemetry != null) {
            try {
                JsonObject request = BridgeCompat.parse(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
                JsonObject result = playerStats(request);
                writeHttpResponse(out, result.get("ok").getAsBoolean() ? 200 : 400, result);
            } catch (RuntimeException malformed) {
                writeHttpResponse(out, 400, new JsonObject());
            } catch (InterruptedException | TimeoutException | ExecutionException unavailable) {
                writeHttpResponse(out, 503, new JsonObject());
            }
        } else if ("POST".equals(head.method) && ("/v1/apply".equals(head.path) || "/v1/adopt".equals(head.path))) {
            boolean adopt = "/v1/adopt".equals(head.path);
            Change change = parseChange(body, adopt);
            if (change == null) {
                writeHttpResponse(out, 400, new JsonObject());
                return;
            }
            if (!whitelistApply) {
                writeHttpResponse(out, 200, blockedChange(change));
                return;
            }
            String leaseId = head.headers.get("x-pixeltail-lease");
            JsonObject answer = leaseId == null ? expiredLease(change) : executeApplyDirect(change, null, leaseId);
            writeHttpResponse(out, 200, answer);
        } else if ("POST".equals(head.method) && ("/v2/apply".equals(head.path) || "/v2/adopt".equals(head.path))) {
            boolean adopt = "/v2/adopt".equals(head.path);
            Change change = parseChange(body, adopt);
            if (change == null) {
                writeHttpResponse(out, 400, new JsonObject());
                return;
            }
            JsonObject answer = executeApplyDirect(change);
            writeHttpResponse(out, 200, answer);
        } else if ("POST".equals(head.method) && "/v2/command".equals(head.path)) {
            JsonObject answer = handleCommandPayload(body);
            if (answer == null) {
                writeHttpResponse(out, 400, new JsonObject());
                return;
            }
            writeHttpResponse(out, 200, answer);
        } else {
            writeHttpResponse(out, 404, new JsonObject());
        }
    }

    private void upgradeWebSocket(Socket socket, InputStream in, OutputStream out, String rawKey) throws IOException {
        String accept;
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((rawKey.trim() + WS_GUID).getBytes(StandardCharsets.ISO_8859_1));
            accept = Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n"
                + "X-PixelTail-Server: " + identity + "\r\n\r\n";
        WsSession client;
        // Register and sample the event cursor under the publisher's lock. The writer
        // cannot start before both the HTTP upgrade and the initial hello are ready.
        synchronized (telemetry != null ? telemetry : wsClients) {
            if (closed || (telemetry != null && telemetry.ending())) {
                return;
            }
            client = new WsSession(socket, out, connections, telemetry == null ? -1 : telemetry.cursor());
            wsClients.add(client);
        }
        try {
            out.write(handshake.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            sockets.put(socket, 0L);
            socket.setSoTimeout(0); // The independent ping deadline also covers partial frames.
            client.upgraded();
            JsonObject snapshot;
            try {
                snapshot = onGameThread(() -> buildSnapshot(true, true));
            } catch (Exception startupBusy) {
                snapshot = unavailableSnapshot();
            }
            client.welcome(hello(snapshot));
            WsFrames frames = new WsFrames();
            while (!socket.isClosed()) {
                Frame frame = frames.read(in);
                if (frame.opcode() == WsFrames.CLOSE) {
                    client.replyClose(frame);
                    break;
                }
                if (closed || !client.canReceive()) {
                    continue; // While closing, only the peer's close acknowledgement matters.
                }
                switch (frame.opcode()) {
                    case WsFrames.PING:
                        client.push(new Frame(WsFrames.PONG, frame.payload()));
                        break;
                    case WsFrames.PONG:
                        client.pong(frame.payload());
                        break;
                    case WsFrames.TEXT: {
                        JsonObject reply = dispatchWsRpc(frame.text(), client);
                        client.push(Frame.text(reply.toString().getBytes(StandardCharsets.UTF_8)));
                        break;
                    }
                }
            }
        } catch (WsFrames.Failure protocol) {
            client.replyClose(Frame.close(protocol.code));
            // Rejection can occur before the masked body has been consumed. Drain
            // only a bounded remainder, never another RPC, to avoid a TCP reset
            // discarding the close code on platforms that reset unread sockets.
            socket.setSoTimeout(100);
            byte[] discard = new byte[4096];
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
            for (int left = 65_536; left > 0 && deadline - System.nanoTime() > 0;) {
                int count = in.read(discard, 0, Math.min(left, discard.length));
                if (count < 0) {
                    break;
                }
                left -= count;
            }
        } catch (SocketException | EOFException closedByPeer) {
            // Normal disconnect during shutdown or reconnect.
        } finally {
            client.close();
            wsClients.remove(client);
            claims.disconnect(client);
            synchronized (this) {
                leases.values().removeIf(lease -> lease.client() == client);
            }
        }
    }

    private JsonObject unavailableSnapshot() {
        JsonObject row = new JsonObject();
        row.addProperty("version", version);
        row.addProperty("loader", loader);
        row.addProperty("roster_available", false);
        row.addProperty("roster_complete", false);
        if (telemetry != null) {
            telemetry.describe(row);
        }
        return row;
    }

    private JsonObject hello(JsonObject snapshot) {
        snapshot.addProperty("type", "hello");
        snapshot.addProperty("protocol", 2);
        snapshot.addProperty("bridge_version", 2);
        snapshot.addProperty("server_identity", identity);
        return snapshot;
    }

    private JsonObject dispatchWsRpc(String text, WsSession client) {
        JsonObject req;
        try {
            req = BridgeCompat.parse(text).getAsJsonObject();
        } catch (RuntimeException malformed) {
            JsonObject err = new JsonObject();
            err.addProperty("type", "res");
            err.addProperty("ok", false);
            err.addProperty("error", "Malformed JSON frame.");
            return err;
        }
        String reqId = req.has("req_id") && req.get("req_id").isJsonPrimitive()
                ? req.get("req_id").getAsString()
                : "";
        if (WhitelistClaims.containsCode(reqId)) reqId = "";
        String method = req.has("method") && req.get("method").isJsonPrimitive()
                ? req.get("method").getAsString()
                : "";
        JsonObject params = req.has("params") && req.get("params").isJsonObject()
                ? req.getAsJsonObject("params")
                : req;

        JsonObject response;
        try {
            switch (method) {
                case "ping": {
                    response = new JsonObject();
                    response.addProperty("ok", true);
                    response.addProperty("pong", System.currentTimeMillis());
                    break;
                }
                case "whitelist.lease": {
                    JsonObject lease = issueLease(client);
                    response = lease == null ? new JsonObject() : lease;
                    response.addProperty("ok", lease != null);
                    if (telemetry != null) {
                        response.addProperty("instance_id", telemetry.instanceId());
                    }
                    break;
                }
                case "whitelist.inspect": {
                    response = onGameThread(() -> buildSnapshot(true, true));
                    response.addProperty("ok", true);
                    break;
                }
                case "status.get": {
                    response = onGameThread(() -> buildSnapshot(false, true));
                    response.addProperty("ok", true);
                    break;
                }
                case "players.stats":
                    response = playerStats(params);
                    break;
                case "whitelist.apply":
                case "whitelist.adopt": {
                    boolean adopt = "whitelist.adopt".equals(method)
                            || (params.has("adopt") && params.get("adopt").isJsonPrimitive()
                            && params.get("adopt").getAsBoolean());
                    Change change = parseChangeObject(params, adopt);
                    if (change == null) {
                        response = new JsonObject();
                        response.addProperty("ok", false);
                        response.addProperty("state", "error");
                        response.addProperty("retryable", false);
                        response.addProperty("detail", "Invalid whitelist change parameters.");
                    } else {
                        String lease = null;
                        if (params.has("lease_id")) {
                            JsonElement supplied = params.get("lease_id");
                            lease = supplied.isJsonPrimitive() && supplied.getAsJsonPrimitive().isString()
                                    ? supplied.getAsString() : "";
                        }
                        response = executeApplyDirect(change, client, lease);
                        response.addProperty("ok", !"error".equals(response.get("state").getAsString()));
                    }
                    break;
                }
                case "command.exec": {
                    response = executeCommandObject(params);
                    break;
                }
                default: {
                    if (WhitelistClaims.handles(method)) {
                        for (String secret : Arrays.asList("owner_token", "code", "ticket", "group_hint", "guard", "request_id")) {
                            JsonElement value = params.get(secret);
                            if (value != null && value.isJsonPrimitive() && reqId.equals(value.getAsString())) {
                                reqId = "";
                            }
                        }
                        response = whitelistAction(method, text, reqId, params, client);
                    } else {
                        response = new JsonObject();
                        response.addProperty("ok", false);
                        response.addProperty("error", WhitelistClaims.containsCode(method)
                                ? "Unsupported RPC method." : "Unsupported RPC method: " + method);
                    }
                    break;
                }
            }
        } catch (Exception failure) {
            response = new JsonObject();
            response.addProperty("ok", false);
            response.addProperty("state", "error");
            response.addProperty("retryable", true);
            response.addProperty("detail", "Server thread timed out or failed.");
        }
        response.addProperty("type", "res");
        response.addProperty("req_id", reqId);
        response.addProperty("protocol", 2);
        response.addProperty("server_identity", identity);
        return response;
    }

    private JsonObject whitelistAction(String method, String text, String reqId, JsonObject params, WsSession client) {
        String reason = claims.reject(method, text, params, reqId);
        if (reason != null) {
            return claims.failed(reason);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        BooleanSupplier active = () -> !closed && !telemetry.ending() && client.canReceive()
                && deadline - System.nanoTime() > 0;
        if (method.startsWith("whitelist.bind_")) {
            CompletableFuture<JsonObject> receipt = new CompletableFuture<>();
            gameTasks.add(receipt);
            try {
                onGameThread(() -> {
                    claims.binding.start(method, params, client, () -> !receipt.isDone() && active.getAsBoolean(),
                            lease -> leaseIsCurrent(lease, true, client, true), gameThread, receipt);
                    return null;
                }, deadline);
                return receipt.get(remaining(deadline), TimeUnit.NANOSECONDS);
            } catch (InterruptedException | TimeoutException | ExecutionException | RuntimeException failure) {
                return claims.binding.failed(params, "unknown");
            } finally {
                receipt.cancel(false);
                gameTasks.remove(receipt);
            }
        }
        try (WhitelistClaims.PromptDelivery delivery = "whitelist.prompt".equals(method)
                ? claims.new PromptDelivery(params.get("ticket").getAsString(), active, deadline) : null) {
            JsonObject response = onGameThread(() -> claims.run(method, params, client, active,
                    lease -> leaseIsCurrent(lease, true, client, true), delivery));
            if (delivery != null && response.get("ok").getAsBoolean() && !delivery.confirm()) {
                return claims.failed("unknown");
            }
            return response;
        } catch (InterruptedException | TimeoutException | ExecutionException | RuntimeException failure) {
            // A timeout cannot establish that an already-running game task made no change.
            boolean read = method.equals("whitelist.enable_preview") || method.equals("whitelist.convert_check");
            return claims.failed(read ? "unavailable" : "unknown");
        }
    }

    private JsonObject playerStats(JsonObject params)
            throws InterruptedException, TimeoutException, ExecutionException {
        BridgeTelemetry source = telemetry;
        JsonObject rejected = new JsonObject();
        rejected.addProperty("ok", false);
        rejected.addProperty("retryable", false);
        rejected.addProperty("error", !playerStats || source == null ? "Unsupported RPC method: players.stats" : "Invalid UUID list.");
        if (!playerStats || source == null || !params.has("uuids") || !params.get("uuids").isJsonArray()) {
            return rejected;
        }
        JsonArray requested = params.getAsJsonArray("uuids");
        if (requested.size() < 1 || requested.size() > 50) {
            return rejected;
        }
        List<UUID> ids = new ArrayList<>(requested.size());
        try {
            for (JsonElement value : requested) {
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                    return rejected;
                }
                UUID id = UUID.fromString(value.getAsString());
                if (!id.toString().equalsIgnoreCase(value.getAsString()) || ids.contains(id)) {
                    return rejected;
                }
                ids.add(id);
            }
        } catch (IllegalArgumentException malformed) {
            return rejected;
        }
        JsonObject result = onGameThread(() -> source.captureStats(ids, backend.status().getAsJsonArray("players")));
        source.completeStats(result);
        result.addProperty("ok", true);
        return result;
    }

    private void broadcast(JsonObject event) {
        if ("player_event".equals(event.get("type").getAsString())) {
            claims.playerChanged(UUID.fromString(event.getAsJsonObject("player").get("uuid").getAsString()));
        }
        if (!closed && !wsClients.isEmpty()) {
            Frame frame = Frame.text(event.toString().getBytes(StandardCharsets.UTF_8));
            for (WsSession client : wsClients) {
                client.push(frame);
            }
        }
    }

    private void broadcastHeartbeat() {
        if (closed || wsClients.isEmpty()) {
            return;
        }
        try {
            JsonObject beat = onGameThread(() -> buildSnapshot(false, true));
            beat.addProperty("type", "heartbeat");
            beat.addProperty("protocol", 2);
            beat.addProperty("server_identity", identity);
            beat.addProperty("at_ms", System.currentTimeMillis());
            broadcast(beat);
        } catch (Exception ignored) {
            // Skip heartbeat if server tick loop is momentarily busy.
        }
    }

    private JsonObject buildSnapshot(boolean includeEntries, boolean includeStatus) {
        JsonObject answer = new JsonObject();
        answer.addProperty("version", backend.version());
        answer.addProperty("loader", backend.loader());
        answer.addProperty("whitelist_enabled", backend.whitelistEnabled());
        if (includeEntries) {
            answer.add("entries", backend.entries());
        }
        if (includeStatus) {
            JsonObject status = backend.status();
            for (Map.Entry<String, JsonElement> item : status.entrySet()) {
                if (!answer.has(item.getKey())) {
                    answer.add(item.getKey(), item.getValue());
                }
            }
            if (telemetry != null) {
                telemetry.describe(answer);
            }
        }
        return answer;
    }

    private JsonObject executeApplyDirect(Change change) {
        return executeApplyDirect(change, null, null);
    }

    private JsonObject executeApplyDirect(Change change, WsSession client, String lease) {
        if (!whitelistApply) {
            return blockedChange(change);
        }
        if (lease != null && !leaseIsCurrent(lease, false, client, false)) {
            return expiredLease(change);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        CompletableFuture<JsonObject> receipt = new CompletableFuture<>();
        BooleanSupplier active = () -> !receipt.isDone() && !closed && (telemetry == null || !telemetry.ending())
                && (client == null || client.canReceive()) && deadline - System.nanoTime() > 0;
        gameTasks.add(receipt);
        try {
            JsonObject rejected = onGameThread(() -> {
                // A timed-out request must not start on a late tick. Once started,
                // the game thread serializes this mutation with every later one.
                if (!active.getAsBoolean() || (lease != null && !leaseIsCurrent(lease, true, client, false))) {
                    return expiredLease(change);
                }
                backend.applyAsync(change, active).whenComplete((reply, failure) -> {
                    if (failure != null) {
                        receipt.completeExceptionally(failure);
                    } else if (deadline - System.nanoTime() <= 0) {
                        // A delayed waiter must not accept a callback that itself arrived late.
                        receipt.completeExceptionally(new TimeoutException());
                    } else {
                        receipt.complete(reply);
                    }
                });
                return null;
            }, deadline);
            if (rejected != null) {
                return rejected;
            }
            // Only the connection worker waits. The game task and any entity task
            // share the original deadline, including time spent waiting for a tick.
            JsonObject answer = receipt.get(remaining(deadline), TimeUnit.NANOSECONDS);
            if (answer == null || !answer.has("state") || !validDisconnectEvidence(change, answer)) {
                throw new IllegalStateException("Unconfirmed whitelist receipt.");
            }
            return answer;
        } catch (TimeoutException | ExecutionException | InterruptedException | RuntimeException failure) {
            JsonObject uncertain = result("error", false, false, true, change.uuid(), null,
                    "Minecraft did not confirm the action. Verify or retry the same owner token.");
            uncertain.addProperty("error_code", "unknown");
            return uncertain;
        } finally {
            receipt.cancel(false);
            gameTasks.remove(receipt);
        }
    }

    private static boolean validDisconnectEvidence(Change change, JsonObject answer) {
        if (!answer.has("kicked_online")) {
            return true; // Pre-async backends may omit the optional evidence field.
        }
        JsonPrimitive kicked = answer.getAsJsonPrimitive("kicked_online");
        return kicked.isBoolean() && (!kicked.getAsBoolean() || (!change.present()
                && "absent".equals(string(answer, "state"))
                && change.uuid().toString().equals(string(answer, "uuid"))
                && answer.getAsJsonPrimitive("verified").isBoolean()
                && answer.get("verified").getAsBoolean()));
    }

    private JsonObject handleCommandPayload(byte[] body) {
        try {
            JsonObject json = BridgeCompat.parse(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            return executeCommandObject(json);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private JsonObject executeCommandObject(JsonObject json) {
        String rawCommand = json.has("command") && json.get("command").isJsonPrimitive()
                ? json.get("command").getAsString()
                : null;
        String actor = json.has("actor") && json.get("actor").isJsonPrimitive()
                ? json.get("actor").getAsString()
                : "admin";
        String expected = null;
        if (json.has("expected_uuid")) {
            try {
                String id = string(json, "expected_uuid");
                if (!UUID.fromString(id).toString().equals(id)
                        || rawCommand == null || !rawCommand.matches("kick [A-Za-z0-9_]{1,16}")) {
                    return blockedKick();
                }
                expected = id;
            } catch (RuntimeException invalid) {
                return blockedKick();
            }
        }
        String target = expected;
        CommandPolicy.Decision decision = commandPolicy.evaluate(rawCommand);
        if (!commandsEnabled || (!uuidKick && (target != null || "kick".equals(decision.root())))) {
            return blockedOperation();
        }
        if (target != null && (!decision.allowed() || !rawCommand.equals(decision.normalizedCommand()))) {
            return blockedKick();
        }
        if (!decision.allowed()) {
            JsonObject denied = new JsonObject();
            denied.addProperty("ok", false);
            denied.addProperty("blocked", true);
            denied.addProperty("command", decision.normalizedCommand());
            denied.addProperty("root", decision.root());
            denied.addProperty("output", "");
            denied.addProperty("detail", decision.reason());
            return denied;
        }
        long started = System.nanoTime();
        try {
            JsonObject res = onGameThread(() -> {
                // Do not yield the game thread between verifying the live identity
                // and issuing the exact command that was authorized for that UUID.
                if (target != null && !matchesKickTarget(target, rawCommand.substring(5))) {
                    return blockedKick();
                }
                return backend.executeCommand(decision.normalizedCommand(), actor);
            });
            if (target != null && res.has("blocked") && res.get("blocked").getAsBoolean()) {
                return blockedKick();
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            res.addProperty("command", decision.normalizedCommand());
            res.addProperty("root", decision.root());
            res.addProperty("duration_ms", elapsedMs);
            if (!res.has("blocked")) {
                res.addProperty("blocked", false);
            }
            return res;
        } catch (TimeoutException | ExecutionException | InterruptedException | RuntimeException failure) {
            JsonObject failed = new JsonObject();
            failed.addProperty("ok", false);
            failed.addProperty("blocked", false);
            if (target == null) {
                failed.addProperty("command", decision.normalizedCommand());
            }
            failed.addProperty("output", "");
            failed.addProperty("detail", "Server thread did not finish command execution in time.");
            return failed;
        }
    }

    /** Keep the normal mutation receipt shape so clients can distinguish a refusal from a lost reply. */
    private static JsonObject blockedChange(Change change) {
        JsonObject denied = blockedOperation();
        denied.addProperty("uuid", change.uuid().toString());
        denied.addProperty("owned", false);
        denied.addProperty("kicked_online", false);
        denied.addProperty("detail", "Whitelist changes are not supported by this backend.");
        return denied;
    }

    private static JsonObject blockedOperation() {
        JsonObject denied = new JsonObject();
        denied.addProperty("ok", false);
        denied.addProperty("state", "error");
        denied.addProperty("blocked", true);
        denied.addProperty("retryable", false);
        denied.addProperty("verified", false);
        denied.addProperty("output", "");
        denied.addProperty("error_code", "unsupported");
        return denied;
    }

    private JsonObject blockedKick() {
        JsonObject denied = new JsonObject();
        denied.addProperty("ok", false);
        denied.addProperty("blocked", true);
        denied.addProperty("output", "");
        denied.addProperty("detail", "Cannot confirm the authorized kick target.");
        return denied;
    }

    private boolean matchesKickTarget(String id, String name) {
        try {
            JsonObject status = backend.status();
            JsonArray players = status.getAsJsonArray("players");
            if (players == null || status.get("online_count").getAsInt() != players.size()) {
                return false;
            }
            boolean matched = false;
            for (JsonElement element : players) {
                JsonObject player = element.getAsJsonObject();
                String currentId = string(player, "uuid");
                String currentName = string(player, "name");
                if (id.equalsIgnoreCase(currentId) || name.equalsIgnoreCase(currentName)) {
                    if (matched || !id.equals(currentId) || !name.equals(currentName)) {
                        return false;
                    }
                    matched = true;
                }
            }
            return matched;
        } catch (RuntimeException incomplete) {
            return false;
        }
    }

    private static Change parseChange(byte[] body, boolean adopt) {
        try {
            JsonObject json = BridgeCompat.parse(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            return parseChangeObject(json, adopt);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static Change parseChangeObject(JsonObject json, boolean adopt) {
        try {
            String uuidText = string(json, "uuid");
            UUID uuid = UUID.fromString(uuidText);
            String name = string(json, "name");
            String owner = string(json, "owner_token");
            JsonPrimitive present = json.getAsJsonPrimitive("present");
            if (!uuid.toString().equalsIgnoreCase(uuidText) || !NAME.matcher(name).matches()
                    || !OWNER.matcher(owner).matches() || present == null || !present.isBoolean()
                    || (adopt && !present.getAsBoolean())) {
                return null;
            }
            return new Change(uuid, name, present.getAsBoolean(), owner, adopt);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private synchronized JsonObject issueLease(WsSession client) {
        long now = System.nanoTime();
        leases.values().removeIf(lease -> lease.expires() - now <= 0);
        if (leases.size() >= MAX_LEASES) {
            return null;
        }
        String id = UUID.randomUUID().toString();
        leases.put(id, new Lease(now + TimeUnit.MILLISECONDS.toNanos(LEASE_MILLIS), client));
        JsonObject response = new JsonObject();
        response.addProperty("lease_id", id);
        response.addProperty("expires_in_ms", LEASE_MILLIS);
        return response;
    }

    private synchronized boolean leaseIsCurrent(String id, boolean consume, WsSession client, boolean wsOnly) {
        Lease lease = leases.get(id);
        // Legacy HTTP leases remain usable for the original v1/v2 writes only.
        if (lease == null || (wsOnly && lease.client() == null)
                || (lease.client() != null && lease.client() != client)) {
            return false;
        }
        if (consume) {
            leases.remove(id);
        }
        return lease.expires() - System.nanoTime() > 0;
    }

    private static JsonObject expiredLease(Change change) {
        return result("error", false, false, true, change.uuid(), null,
                "The whitelist operation lease expired or was already used. Recheck the desired state before retrying.");
    }

    private JsonObject onGameThread(Supplier<JsonObject> action)
            throws InterruptedException, TimeoutException, ExecutionException {
        return onGameThread(action, System.nanoTime() + TimeUnit.SECONDS.toNanos(6));
    }

    private static long remaining(long deadline) throws TimeoutException {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            throw new TimeoutException();
        }
        return left;
    }

    private JsonObject onGameThread(Supplier<JsonObject> action, long deadline)
            throws InterruptedException, TimeoutException, ExecutionException {
        FutureTask<JsonObject> task = new FutureTask<>(action::get);
        gameTasks.add(task);
        try {
            if (closed) {
                throw new RejectedExecutionException("Bridge is stopping.");
            }
            gameThread.execute(task);
            return task.get(remaining(deadline), TimeUnit.NANOSECONDS);
        } finally {
            gameTasks.remove(task);
            task.cancel(false);
        }
    }

    private static String string(JsonObject object, String key) {
        JsonPrimitive value = object.getAsJsonPrimitive(key);
        if (value == null || !value.isString()) {
            throw new IllegalArgumentException("Expected a JSON string.");
        }
        return value.getAsString();
    }

    public static JsonObject result(String state, boolean owned, boolean verified, boolean retryable,
            UUID uuid, String name, String detail) {
        return result(state, owned, verified, retryable, uuid, name, false, detail);
    }

    public static JsonObject result(String state, boolean owned, boolean verified, boolean retryable,
            UUID uuid, String name, boolean kickedOnline, String detail) {
        JsonObject result = new JsonObject();
        result.addProperty("state", state);
        result.addProperty("owned", owned);
        result.addProperty("verified", verified);
        result.addProperty("retryable", retryable);
        result.addProperty("uuid", uuid.toString());
        result.addProperty("name", name);
        result.addProperty("kicked_online", kickedOnline);
        result.addProperty("detail", detail);
        return result;
    }

    private void writeHttpResponse(OutputStream out, int status, JsonObject body) throws IOException {
        body.addProperty("protocol", 2);
        body.addProperty("bridge_version", 2);
        body.addProperty("server_identity", identity);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        String reason;
        switch (status) {
            case 200: reason = "OK"; break;
            case 400: reason = "Bad Request"; break;
            case 401: reason = "Unauthorized"; break;
            case 404: reason = "Not Found"; break;
            case 409: reason = "Conflict"; break;
            case 413: reason = "Payload Too Large"; break;
            default: reason = "Service Unavailable"; break;
        }
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "Content-Length: " + bytes.length + "\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bytes);
        out.flush();
    }

    private static final class HttpHead {
        private final String method;
        private final String path;
        private final Map<String, String> headers;

        private HttpHead(String method, String path, Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.headers = headers;
        }
    }

    private static HttpHead readHttpHead(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(512);
        int matched = 0;
        while (buffer.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            buffer.write(b);
            if ((matched == 0 && b == '\r') || (matched == 1 && b == '\n')
                    || (matched == 2 && b == '\r') || (matched == 3 && b == '\n')) {
                matched++;
                if (matched == 4) {
                    break;
                }
            } else {
                matched = b == '\r' ? 1 : 0;
            }
        }
        if (matched != 4) {
            return null;
        }
        String[] lines = buffer.toString(StandardCharsets.ISO_8859_1.name()).split("\r\n");
        if (lines.length == 0) {
            return null;
        }
        String[] parts = lines[0].split(" ");
        if (parts.length < 3) {
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                headers.put(
                        lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        lines[i].substring(colon + 1).trim());
            }
        }
        return new HttpHead(parts[0].trim(), parts[1].trim(), headers);
    }

    @Override
    public void close() {
        finish(true);
    }

    public void closeUnclean() {
        finish(false);
    }

    private void finish(boolean clean) {
        synchronized (telemetry != null ? telemetry : wsClients) {
            if (closed) {
                return;
            }
            if (telemetry != null) {
                telemetry.finish(clean);
            }
            closed = true;
        }
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // Already closed.
        }
        heartbeatScheduler.shutdownNow();
        // Release readers waiting on a busy server, including any unfinished hello.
        for (Future<?> task : gameTasks) {
            task.cancel(false);
        }
        List<WsSession> clients = new ArrayList<>(wsClients);
        for (WsSession client : clients) {
            client.welcome(hello(unavailableSnapshot()));
            client.push(Frame.close(1001));
        }
        try {
            // One deadline for all peers, including the close acknowledgement. Only
            // final shutdown may wait. A non-reading client cannot delay normal ticks.
            CompletableFuture.allOf(clients.stream().map(c -> c.disconnected)
                    .toArray(CompletableFuture<?>[]::new)).get(WsSession.DRAIN_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException unavailable) {
            // Force release below if any peer missed the deadline.
        } finally {
            sockets.keySet().forEach(WhitelistHttp::closeSocket);
            connections.shutdownNow();
        }
    }
}
