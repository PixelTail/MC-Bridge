package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WhitelistHttp.Backend;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimState;
import cn.pixeltail.whitelist.WhitelistHttp.ClaimTarget;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** WS-only, instance-bound operations. No console or HTTP fallback. */
final class WhitelistClaims {
    private static final int REVIEW_MS = 120_000;
    private static final int CHALLENGE_MS = 600_000;
    private static final int MAX_PENDING = 512;
    private static final int MAX_TICKETS = 2048;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern TICKET = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern CODE = Pattern.compile("PT(?:-[A-HJ-NP-Z2-9]{4}){3}");
    private static final Pattern GROUP_HINT = Pattern.compile("[\u3400-\u9fffA-Za-z0-9 _·-]{1,24}");
    private static final Pattern PRIVATE_HINT = Pattern.compile(
            "PT(?:[-_ ]*[A-HJ-NP-Z2-9]){12}|PT(?:-[A-Z0-9]{4}){3}|"
            + "口令|密码|密钥|令牌|验证码|凭据|授权码|认领码|私钥|password|passwd|bearer |token|secret|"
            + "openid|api[-_ ]?key|(?:sk|ghp|github_pat|xox[baprs])[-_][A-Za-z0-9_-]{8,}",
            Pattern.CASE_INSENSITIVE);
    private static final Map<String, Set<String>> FIELDS;
    static {
        Map<String, Set<String>> fields = new HashMap<>();
        fields.put("whitelist.enable_preview", new HashSet<>(Arrays.asList("instance_id")));
        fields.put("whitelist.enable", new HashSet<>(Arrays.asList("instance_id", "review_id", "confirmed", "lease_id")));
        fields.put("whitelist.prompt", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "ticket", "code")));
        fields.put("whitelist.bind_reply", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "request_id", "reason")));
        fields.put("whitelist.bind_notice", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "remaining_seconds")));
        fields.put("whitelist.bind_expire", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "entry_id", "guard", "lease_id")));
        fields.put("whitelist.convert", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "ticket", "owner_token", "lease_id")));
        fields.put("whitelist.convert_check", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "owner_token")));
        fields.put("whitelist.convert_release", new HashSet<>(Arrays.asList("instance_id", "uuid", "name", "owner_token", "lease_id")));
        FIELDS = Collections.unmodifiableMap(fields);
    }

    private static final class Member {
        private final String name;
        private final boolean managed;

        private Member(String name, boolean managed) {
            this.name = name;
            this.managed = managed;
        }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof Member)) return false;
            Member other = (Member) value;
            return Objects.equals(name, other.name)
                    && managed == other.managed;
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, managed);
        }
    }

    private static final class Impact {
        private final boolean enabled;
        private final Map<UUID, Member> listed;
        private final Map<UUID, Member> online;
        private final int unlisted;

        private Impact(boolean enabled, Map<UUID, Member> listed, Map<UUID, Member> online, int unlisted) {
            this.enabled = enabled;
            this.listed = listed;
            this.online = online;
            this.unlisted = unlisted;
        }

        boolean enabled() { return enabled; }
        Map<UUID, Member> listed() { return listed; }
        Map<UUID, Member> online() { return online; }
        int unlisted() { return unlisted; }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof Impact)) return false;
            Impact other = (Impact) value;
            return enabled == other.enabled
                    && Objects.equals(listed, other.listed)
                    && Objects.equals(online, other.online)
                    && unlisted == other.unlisted;
        }

        @Override
        public int hashCode() {
            return Objects.hash(enabled, listed, online, unlisted);
        }
    }

    private static final class Review {
        private final String id;
        private final long expires;
        private final Impact impact;

        private Review(String id, long expires, Impact impact) {
            this.id = id;
            this.expires = expires;
            this.impact = impact;
        }

        String id() { return id; }
        long expires() { return expires; }
        Impact impact() { return impact; }
    }

    private static final class Challenge {
        private final WsSession client;
        private final UUID id;
        private final String name;
        private final long expires;
        private final WeakReference<Object> player;
        private final WeakReference<Object> entry;
        private volatile boolean delivered;

        private Challenge(WsSession client,
                UUID id,
                String name,
                long expires,
                WeakReference<Object> player,
                WeakReference<Object> entry) {
            this.client = client;
            this.id = id;
            this.name = name;
            this.expires = expires;
            this.player = player;
            this.entry = entry;
        }

        WsSession client() { return client; }
        UUID id() { return id; }
        String name() { return name; }
        long expires() { return expires; }
        boolean matches(ClaimTarget target) {
            return validTarget(target) && player.get() == target.player() && entry.get() == target.entry();
        }
    }

    /** One delivery attempt. A queued message alone never makes its challenge redeemable. */
    final class PromptDelivery implements AutoCloseable {
        private final String ticket;
        private final BooleanSupplier active;
        private final long deadline;
        private volatile Challenge current;
        private volatile CompletableFuture<Boolean> completion;
        private volatile boolean closed;

        PromptDelivery(String ticket, BooleanSupplier active, long deadline) {
            this.ticket = ticket;
            this.active = active;
            this.deadline = deadline;
        }

        synchronized boolean reserve(Challenge value) {
            if (closed || !active.getAsBoolean()) {
                return false;
            }
            current = value;
            challenges.put(ticket, value);
            return true;
        }

        void submitted(CompletionStage<Boolean> stage) {
            completion = stage.toCompletableFuture();
            if (closed) {
                completion.cancel(false);
            }
        }

        private boolean valid() {
            return !closed && current != null && active.getAsBoolean()
                    && telemetry.nowNanos() - current.expires() < 0 && challenges.get(ticket) == current;
        }

        boolean canSend(ClaimTarget target) {
            if (!valid() || (completion != null && completion.isDone())) {
                return false;
            }
            try {
                return backend.promptTargetCurrent(current.id(), current.name(), target) && valid();
            } catch (IOException | RuntimeException uncertain) {
                return false;
            }
        }

        /** Only called by the socket worker, never on the game or entity thread. */
        boolean confirm() throws InterruptedException, ExecutionException, TimeoutException {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0 || !valid() || !Boolean.TRUE.equals(completion.get(remaining, TimeUnit.NANOSECONDS))
                    || !valid()) {
                return false;
            }
            current.delivered = true;
            return true;
        }

        @Override
        public void close() {
            synchronized (this) {
                closed = true;
                if (current != null && !current.delivered) {
                    challenges.remove(ticket, current);
                }
            }
            if (completion != null && !completion.isDone()) {
                completion.cancel(false);
            }
        }
    }

    private final Backend backend;
    final BindingRequests requests;
    final BindingTimeout binding;
    private final BridgeTelemetry telemetry;
    private final List<String> features;
    private final Map<WsSession, Review> reviews = new ConcurrentHashMap<>();
    private final Map<String, Challenge> challenges = new ConcurrentHashMap<>();
    // Only spent tickets and cooldowns survive disconnect. Never cache the private code.
    private final Map<String, Long> tickets = new ConcurrentHashMap<>();
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();

    WhitelistClaims(Backend backend, BridgeTelemetry telemetry) {
        this.backend = backend;
        this.telemetry = telemetry;
        requests = new BindingRequests(backend, telemetry);
        binding = new BindingTimeout(backend, telemetry, requests);
        List<String> supported = new ArrayList<>();
        if (telemetry != null) {
            if (backend.supportsBindingCommand()) {
                supported.add("whitelist.bind_command");
                if (backend.supportsWhitelistConvert() && backend.supportsWhitelistRelease()
                        && backend.supportsWhitelistApply()) {
                    supported.add("whitelist.bind_timeout");
                }
            }
            if (backend.supportsWhitelistEnable()) {
                supported.add("whitelist.enable");
            }
            if (backend.supportsWhitelistConvert()) {
                supported.add("whitelist.convert");
                if (backend.supportsWhitelistRelease()) {
                    supported.add("whitelist.convert_release");
                }
            }
        }
        features = Collections.unmodifiableList(supported);
    }

    List<String> features() {
        return features;
    }

    void disconnect(WsSession client) {
        requests.disconnect(client);
        binding.disconnect(client);
        reviews.remove(client);
        challenges.values().removeIf(value -> value.client() == client);
    }

    void playerChanged(UUID id) {
        requests.playerChanged(id);
        binding.playerChanged(id);
        invalidateChallenge(id);
    }

    private void invalidateChallenge(UUID id) {
        challenges.values().removeIf(value -> value.id().equals(id));
    }

    void expire() {
        if (features.isEmpty()) {
            return;
        }
        long now = telemetry.nowNanos();
        requests.expire(now);
        binding.clean();
        reviews.values().removeIf(review -> now - review.expires() >= 0);
        challenges.values().removeIf(challenge -> now - challenge.expires() >= 0);
        tickets.values().removeIf(until -> now - until >= 0);
        cooldowns.values().removeIf(until -> now - until >= 0);
    }

    static boolean handles(String method) {
        return FIELDS.containsKey(method);
    }

    static boolean containsCode(String text) { return CODE.matcher(text).find(); }

    private static boolean canonical(String text) {
        try {
            return UUID.fromString(text).toString().equals(text);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean optional(String method, String field) {
        switch (method) {
            case "whitelist.prompt":
                return "group_hint".equals(field) || "request_id".equals(field);
            case "whitelist.bind_notice":
                return "group_hint".equals(field) || "entry_id".equals(field) || "probe".equals(field);
            case "whitelist.bind_reply":
                return "remaining_seconds".equals(field);
            default:
                return false;
        }
    }

    // A JSON tree loses duplicate keys. Reject duplicate and unexpected fields
    // in privileged frames before handing any request to the server thread.
    private static boolean validEnvelope(String text, String method) {
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            Set<String> keys = new HashSet<>();
            Set<String> fields = new HashSet<>();
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!keys.add(key)) {
                    return false;
                }
                if ("params".equals(key)) {
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String field = reader.nextName();
                        JsonToken type = "confirmed".equals(field) || "probe".equals(field)
                                ? JsonToken.BOOLEAN : "remaining_seconds".equals(field) ? JsonToken.NUMBER : JsonToken.STRING;
                        if (!fields.add(field) || (!optional(method, field) && !FIELDS.get(method).contains(field))
                                || reader.peek() != type) {
                            return false;
                        }
                        reader.skipValue();
                    }
                    reader.endObject();
                } else if (("req_id".equals(key) || "method".equals(key)) && reader.peek() == JsonToken.STRING) {
                    reader.skipValue();
                } else {
                    return false;
                }
            }
            reader.endObject();
            fields.removeIf(field -> optional(method, field));
            return reader.peek() == JsonToken.END_DOCUMENT && keys.size() == 3 && fields.equals(FIELDS.get(method));
        } catch (IOException | RuntimeException malformed) {
            return false;
        }
    }

    String reject(String method, String text, JsonObject params, String requestId) {
        String feature;
        switch (method) {
            case "whitelist.bind_reply":
            case "whitelist.bind_notice":
                feature = "whitelist.bind_command";
                break;
            case "whitelist.bind_expire":
                feature = "whitelist.bind_timeout";
                break;
            case "whitelist.enable":
            case "whitelist.enable_preview":
                feature = "whitelist.enable";
                break;
            case "whitelist.convert_release":
                feature = "whitelist.convert_release";
                break;
            default:
                feature = "whitelist.convert";
        }
        if (!features.contains(feature)) {
            return "unsupported";
        }
        if (!requestId.matches("[A-Za-z0-9_-]{1,64}") || !validEnvelope(text, method)) {
            return "invalid_request";
        }
        if (!telemetry.instanceId().equals(params.get("instance_id").getAsString())) {
            return "wrong_instance";
        }
        if ("whitelist.prompt".equals(method)
                && params.has("request_id") != features.contains("whitelist.bind_command")) {
            return "invalid_request_id";
        }
        for (String key : Arrays.asList("entry_id", "guard", "request_id")) {
            if (params.has(key) && !TICKET.matcher(params.get(key).getAsString()).matches()) return "invalid_request";
        }
        if (params.has("reason") && !BindingTimeout.validReason(params.get("reason").getAsString())) {
            return "invalid_request";
        }
        if (params.has("remaining_seconds")) {
            String remaining = params.get("remaining_seconds").getAsString();
            if (!remaining.matches("-1|0|[1-9][0-9]{0,3}") || Integer.parseInt(remaining) > 1800
                    || ("-1".equals(remaining) && !"whitelist.bind_notice".equals(method))) return "invalid_request";
            if ("whitelist.bind_notice".equals(method) && !"-1".equals(remaining)
                    && !features.contains("whitelist.bind_timeout")) return "unsupported";
        }
        for (String key : Arrays.asList("review_id", "lease_id", "uuid")) {
            if (params.has(key) && !canonical(params.get(key).getAsString())) {
                return "invalid_request";
            }
        }
        if (params.has("group_hint")) {
            String hint = params.get("group_hint").getAsString();
            if (!GROUP_HINT.matcher(hint).matches() || hint.startsWith(" ") || hint.endsWith(" ")
                    || PRIVATE_HINT.matcher(hint).find()) {
                return "invalid_request";
            }
        }
        if ((params.has("ticket") && !TICKET.matcher(params.get("ticket").getAsString()).matches())
                || (params.has("code") && !CODE.matcher(params.get("code").getAsString()).matches())
                || (params.has("name") && !NAME.matcher(params.get("name").getAsString()).matches())
                || (params.has("owner_token") && !WhitelistHttp.OWNER.matcher(params.get("owner_token").getAsString()).matches())) {
            return "invalid_request";
        }
        return null;
    }

    private JsonObject result(boolean ok, String state) {
        JsonObject row = new JsonObject();
        row.addProperty("instance_id", telemetry == null ? null : telemetry.instanceId());
        row.addProperty("ok", ok);
        row.addProperty("verified", ok);
        row.addProperty("state", state);
        return row;
    }

    JsonObject failed(String error) {
        JsonObject row = result(false, "error");
        row.addProperty("error_code", error);
        row.addProperty("retryable", false);
        return row;
    }

    private JsonObject receipt(String state, UUID id, String name) {
        JsonObject row = result(true, state);
        row.addProperty("uuid", id.toString());
        row.addProperty("name", name);
        if ("prompted".equals(state)) {
            row.addProperty("prompted", true);
            row.addProperty("expires_in_ms", CHALLENGE_MS);
        } else {
            row.addProperty("present", !"missing".equals(state));
            row.addProperty("owned", "present".equals(state) || "owned".equals(state));
            row.addProperty("kicked_online", false);
        }
        return row;
    }

    /** All native reads and decisions in this method belong to a single game task. */
    JsonObject run(String method, JsonObject params, WsSession client, BooleanSupplier active,
            Predicate<String> consumeLease, PromptDelivery delivery) {
        if (!active.getAsBoolean()) {
            return failed("unavailable");
        }
        try {
            if ("whitelist.enable_preview".equals(method)) {
                return preview(client);
            }
            if ("whitelist.enable".equals(method)) {
                return enable(params, client, active, consumeLease);
            }
            UUID id = UUID.fromString(params.get("uuid").getAsString());
            String name = params.get("name").getAsString();
            // A command conflict after startup must not silently fall back to
            // legacy unsolicited prompts. Keep exact ownership recovery usable.
            if (features.contains("whitelist.bind_command")
                    && ("whitelist.prompt".equals(method) || "whitelist.convert".equals(method))
                    && !backend.supportsBindingCommand()) {
                playerChanged(id);
                return failed("unavailable");
            }
            if ("whitelist.prompt".equals(method)) {
                return prompt(id, name, params, client, active, delivery);
            }
            String owner = params.get("owner_token").getAsString();
            switch (method) {
                case "whitelist.convert":
                    return convert(id, name, owner, params, client, active, consumeLease);
                case "whitelist.convert_check":
                    return receipt(backend.checkClaim(id, name, owner).name().toLowerCase(Locale.ROOT), id, name);
                case "whitelist.convert_release":
                    return release(id, name, owner, params, active, consumeLease);
                default:
                    return failed("unsupported");
            }
        } catch (IOException | RuntimeException unavailable) {
            // Exceptions after a write has started are handled locally as unknown.
            return failed("unavailable");
        }
    }

    private static Map<UUID, Member> members(JsonArray rows, boolean whitelist) throws IOException {
        Map<UUID, Member> members = new HashMap<>();
        for (JsonElement element : rows) {
            JsonObject row = element.getAsJsonObject();
            String key = row.get("uuid").getAsString();
            String name = row.get("name").getAsString();
            if (!row.getAsJsonPrimitive("uuid").isString() || !canonical(key)
                    || !row.getAsJsonPrimitive("name").isString() || !NAME.matcher(name).matches()
                    || (whitelist && !row.getAsJsonPrimitive("managed").isBoolean())) {
                throw new IOException("Incomplete whitelist review.");
            }
            Member member = new Member(name, whitelist && row.get("managed").getAsBoolean());
            if (members.put(UUID.fromString(key), member) != null) {
                throw new IOException("Ambiguous whitelist review.");
            }
        }
        return members;
    }

    private Impact impact() throws IOException {
        Map<UUID, Member> whitelist = members(backend.previewEntries(), true);
        JsonObject status = backend.status();
        Map<UUID, Member> online = members(status.getAsJsonArray("players"), false);
        boolean enabled = backend.whitelistEnabled();
        if (!status.getAsJsonPrimitive("online_count").isNumber()
                || !Integer.toString(online.size()).equals(status.get("online_count").getAsString())
                || !status.getAsJsonPrimitive("whitelist_enabled").isBoolean()
                || status.get("whitelist_enabled").getAsBoolean() != enabled
                || (status.has("roster_complete") && !status.get("roster_complete").getAsBoolean())
                || (status.has("roster_available") && !status.get("roster_available").getAsBoolean())) {
            throw new IOException("Incomplete online roster.");
        }
        int unlisted = 0;
        for (UUID id : online.keySet()) {
            if (!whitelist.containsKey(id)) {
                ++unlisted;
            }
        }
        return new Impact(enabled, whitelist, online, unlisted);
    }

    private JsonObject preview(WsSession client) throws IOException {
        reviews.remove(client);
        Impact impact = impact();
        String id = UUID.randomUUID().toString();
        reviews.put(client, new Review(id, telemetry.nowNanos() + TimeUnit.MILLISECONDS.toNanos(REVIEW_MS), impact));
        JsonObject row = result(true, "preview");
        row.addProperty("review_id", id);
        row.addProperty("expires_in_ms", REVIEW_MS);
        row.addProperty("whitelist_enabled", impact.enabled());
        row.addProperty("whitelist_count", impact.listed().size());
        row.addProperty("online_count", impact.online().size());
        row.addProperty("unlisted_online", impact.unlisted());
        return row;
    }

    private JsonObject enable(JsonObject params, WsSession client, BooleanSupplier active,
            Predicate<String> consumeLease) throws IOException {
        Review review = reviews.get(client);
        if (review == null || !review.id().equals(params.get("review_id").getAsString())
                || !reviews.remove(client, review) || telemetry.nowNanos() - review.expires() >= 0) {
            return failed("invalid_review");
        }
        if (!params.get("confirmed").getAsBoolean()) {
            return failed("invalid_request");
        }
        Impact current = impact();
        if (current.enabled()) {
            return failed("already_enabled");
        }
        if (!review.impact().equals(current)) {
            return failed("changed");
        }
        if (!active.getAsBoolean() || telemetry.nowNanos() - review.expires() >= 0) {
            return failed("invalid_review");
        }
        if (!consumeLease.test(params.get("lease_id").getAsString())) {
            return failed("expired_lease");
        }
        try {
            if (!backend.enableWhitelist() || !backend.whitelistEnabled()) {
                return failed("unknown");
            }
            JsonObject row = result(true, "enabled");
            row.addProperty("whitelist_enabled", true);
            return row;
        } catch (IOException | RuntimeException uncertain) {
            return failed("unknown");
        }
    }

    private static boolean validTarget(ClaimTarget target) {
        return target != null && target.player() != null && target.entry() != null;
    }

    private JsonObject prompt(UUID id, String name, JsonObject params, WsSession client,
            BooleanSupplier active, PromptDelivery delivery)
            throws IOException {
        String ticket = params.get("ticket").getAsString();
        expire();
        if (tickets.containsKey(ticket)) {
            return failed("invalid_ticket");
        }
        if (cooldowns.containsKey(id) || tickets.size() >= MAX_TICKETS || challenges.size() >= MAX_PENDING) {
            return failed("rate_limited");
        }
        if (!backend.whitelistEnabled()) {
            return failed("ineligible");
        }
        ClaimTarget target = backend.claimTarget(id, name);
        if (!validTarget(target) || !active.getAsBoolean()) {
            return failed("ineligible");
        }
        if (features.contains("whitelist.bind_command")
                && !requests.authorize(id, name, client, params.get("request_id").getAsString(), target.player())) {
            return failed("invalid_request_id");
        }
        long now = telemetry.nowNanos();
        long expires = now + TimeUnit.MILLISECONDS.toNanos(CHALLENGE_MS);
        cooldowns.put(id, now + TimeUnit.SECONDS.toNanos(60));
        tickets.put(ticket, expires);
        invalidateChallenge(id);
        if (!delivery.reserve(new Challenge(client, id, name, expires,
                new WeakReference<>(target.player()), new WeakReference<>(target.entry())))) {
            return failed("unavailable");
        }
        try {
            String code = params.get("code").getAsString();
            String group = params.has("group_hint") ? "「" + params.get("group_hint").getAsString() + "」" : "已关联的 ";
            String message = "[PixelTail] 本服白名单认领。请在" + group + "QQ 群发送 @机器人 /mc 认领 "
                    + code + " 完成认领。认领后仅将你在本服的手动白名单转入托管。验证码 10 分钟内有效，请勿转发。";
            delivery.submitted(backend.promptClaimAsync(target, message, () -> delivery.canSend(target)));
            return receipt("prompted", id, name);
        } catch (IOException | RuntimeException uncertain) {
            challenges.remove(ticket);
            return failed("unknown");
        }
    }

    private JsonObject convert(UUID id, String name, String owner, JsonObject params, WsSession client,
            BooleanSupplier active, Predicate<String> consumeLease) throws IOException {
        String ticket = params.get("ticket").getAsString();
        Challenge challenge = challenges.get(ticket);
        if (challenge == null || !challenge.delivered || challenge.client() != client
                || !challenges.remove(ticket, challenge)
                || !challenge.id().equals(id) || !challenge.name().equals(name)
                || telemetry.nowNanos() - challenge.expires() >= 0) {
            return failed("invalid_ticket");
        }
        if (!backend.whitelistEnabled()) {
            return failed("ineligible");
        }
        ClaimTarget target = backend.claimTarget(id, name);
        if (!challenge.matches(target) || backend.checkClaim(id, name, owner) != ClaimState.MANUAL) {
            return failed("changed");
        }
        if (!active.getAsBoolean() || telemetry.nowNanos() - challenge.expires() >= 0) {
            return failed("invalid_ticket");
        }
        if (!consumeLease.test(params.get("lease_id").getAsString())) {
            return failed("expired_lease");
        }
        try {
            if (!backend.convertClaim(id, name, owner, target)
                    || backend.checkClaim(id, name, owner) != ClaimState.OWNED) {
                return failed("unknown");
            }
            binding.playerChanged(id);
            return receipt("present", id, name);
        } catch (IOException | RuntimeException uncertain) {
            return failed("unknown");
        }
    }

    private JsonObject release(UUID id, String name, String owner, JsonObject params, BooleanSupplier active,
            Predicate<String> consumeLease) throws IOException {
        ClaimState state = backend.checkClaim(id, name, owner);
        if (!active.getAsBoolean() || !consumeLease.test(params.get("lease_id").getAsString())) {
            return failed("expired_lease");
        }
        if (state == ClaimState.MANUAL || state == ClaimState.MISSING) {
            return receipt(state.name().toLowerCase(Locale.ROOT), id, name);
        }
        if (state != ClaimState.OWNED) {
            return failed("changed");
        }
        try {
            if (!backend.releaseClaim(id, name, owner) || backend.checkClaim(id, name, owner) != ClaimState.MANUAL) {
                return failed("unknown");
            }
            return receipt("manual", id, name);
        } catch (IOException | RuntimeException uncertain) {
            return failed("unknown");
        }
    }
}
