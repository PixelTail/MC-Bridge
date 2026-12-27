package cn.pixeltail.whitelist;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** Authorization for every HTTP and WS command, before scheduling it on the game thread. */
public final class CommandPolicy {
    public static final int MAX_COMMAND_LENGTH = 512;
    private static final Pattern ROOT = Pattern.compile("(?:[a-z0-9_.-]+:)?[a-z0-9_.-]+");
    private static final Pattern PLAYER = Pattern.compile("[a-zA-Z0-9_]{3,16}");
    private static final Pattern TIME_QUERY = Pattern.compile("query +(day|daytime|gametime)");
    private static final Set<String> DEFAULT_ALLOW = names(
            "list", "tps", "mspt", "neoforge", "spark", "time", "version", "help", "say", "kick", "save-all"
    );
    // A local allow_commands entry cannot silently undo the built-in exclusions.
    private static final Set<String> DANGEROUS = names(
            "stop", "restart", "reload", "rl", "op", "deop", "ban", "pardon", "ban-ip", "pardon-ip",
            "whitelist", "save-off", "debug", "perf", "jfr", "plugman", "pixeltail",
            "execute", "function", "schedule", "datapack", "return", "sudo", "runas", "dispatch",
            "setblock", "fill", "clone", "summon", "give", "item", "data", "trigger", "bossbar",
            "scoreboard", "forceload", "commandblock", "tick", "gamerule", "gamemode"
    );

    private final boolean commandsEnabled;
    private final Set<String> deniedRoots;
    private final Set<String> allowedRoots;
    private final Set<String> dangerousOverrides;

    public static final class Decision {
        private final boolean allowed;
        private final String normalizedCommand;
        private final String root;
        private final String reason;

        public Decision(boolean allowed, String normalizedCommand, String root, String reason) {
            this.allowed = allowed;
            this.normalizedCommand = normalizedCommand;
            this.root = root;
            this.reason = reason;
        }

        public boolean allowed() { return allowed; }
        public String normalizedCommand() { return normalizedCommand; }
        public String root() { return root; }
        public String reason() { return reason; }

        @Override
        public boolean equals(Object value) {
            if (this == value) return true;
            if (!(value instanceof Decision)) return false;
            Decision other = (Decision) value;
            return allowed == other.allowed
                    && Objects.equals(normalizedCommand, other.normalizedCommand)
                    && Objects.equals(root, other.root)
                    && Objects.equals(reason, other.reason);
        }

        @Override
        public int hashCode() {
            return Objects.hash(allowed, normalizedCommand, root, reason);
        }
    }

    private static Set<String> names(String... values) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
    }

    private static Set<String> snapshot(Set<String> values) {
        Set<String> copy = new HashSet<>(values);
        if (copy.contains(null)) {
            throw new NullPointerException("Null command name.");
        }
        return Collections.unmodifiableSet(copy);
    }

    public CommandPolicy(boolean commandsEnabled, Set<String> deniedRoots, Set<String> allowedRoots) {
        this(commandsEnabled, deniedRoots, allowedRoots, Collections.emptySet());
    }

    private CommandPolicy(boolean enabled, Set<String> deny, Set<String> allow, Set<String> overrides) {
        commandsEnabled = enabled;
        deniedRoots = snapshot(deny);
        allowedRoots = allow.isEmpty() ? DEFAULT_ALLOW : snapshot(allow);
        dangerousOverrides = snapshot(overrides);
    }

    public static CommandPolicy defaults() {
        return new CommandPolicy(true, Collections.emptySet(), Collections.emptySet());
    }

    public static CommandPolicy fromProperties(Properties props) {
        boolean enabled = "true".equalsIgnoreCase(props.getProperty("commands_enabled", "true").trim());
        String configured = props.getProperty("allow_commands", "");
        Set<String> allow = splitCsv(configured);
        if (configured.codePoints().anyMatch(c -> !Character.isWhitespace(c)) && allow.isEmpty()) {
            enabled = false;
        }
        return new CommandPolicy(enabled, splitCsv(props.getProperty("deny_commands", "")), allow,
                splitCsv(props.getProperty("allow_dangerous_commands", "")));
    }

    private static boolean explicitlyListed(Set<String> roots, String token, String bare) {
        // A bare name may address the same vanilla command, never a third-party namespace.
        return roots.contains(token) || (token.startsWith("minecraft:") && roots.contains(bare));
    }

    public Decision evaluate(String rawCommand) {
        if (!commandsEnabled) {
            return new Decision(false, "", "", "Remote console command execution is disabled on this server.");
        }
        if (rawCommand == null || rawCommand.codePoints().allMatch(Character::isWhitespace)) {
            return new Decision(false, "", "", "Command must not be empty.");
        }
        if (rawCommand.length() > MAX_COMMAND_LENGTH) {
            return new Decision(false, "", "", "Command must be 1.." + MAX_COMMAND_LENGTH + " characters.");
        }
        if (rawCommand.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
            return new Decision(false, "", "", "Command must not contain control characters.");
        }
        String command = rawCommand.trim();
        if (command.startsWith("/")) {
            command = command.substring(1).trim();
        }
        int space = command.indexOf(' ');
        String token = (space < 0 ? command : command.substring(0, space)).toLowerCase(Locale.ROOT);
        if (!ROOT.matcher(token).matches()) {
            return new Decision(false, "", "", "Invalid command namespace prefix.");
        }
        String bare = token.substring(token.indexOf(':') + 1);
        if ("qqbind".equals(bare)) {
            return new Decision(false, "", bare, "Binding commands are available only to the in-game player.");
        }
        boolean dangerous = DANGEROUS.contains(bare);
        if (deniedRoots.contains(token) || deniedRoots.contains(bare)
                || (dangerous && !explicitlyListed(dangerousOverrides, token, bare))) {
            return new Decision(false, command, bare, "Command is blocked by the server security policy.");
        }
        if (!explicitlyListed(allowedRoots, token, bare)) {
            return new Decision(false, command, bare, "Command is not in this server's allowed command list.");
        }
        String args = space < 0 ? "" : command.substring(space + 1).trim();
        boolean safe;
        switch (bare) {
            case "kick":
                safe = PLAYER.matcher(args).matches();
                break;
            case "time":
                safe = TIME_QUERY.matcher(args).matches();
                break;
            case "neoforge":
            case "spark":
                safe = args.equals("tps");
                break;
            case "say":
                safe = !args.isEmpty();
                break;
            case "list":
            case "tps":
            case "mspt":
            case "version":
            case "help":
            case "save-all":
                safe = args.isEmpty();
                break;
            default:
                safe = true; // Explicit local extensions have already passed both policy checks.
        }
        if (!safe) {
            return new Decision(false, command, bare, "Command arguments are blocked by the server security policy.");
        }
        return new Decision(true, command, bare, "");
    }

    private static Set<String> splitCsv(String raw) {
        Set<String> items = new HashSet<>();
        for (String piece : raw.split(",")) {
            String token = piece.trim().toLowerCase(Locale.ROOT);
            if (token.startsWith("/")) {
                token = token.substring(1).trim();
            }
            if (ROOT.matcher(token).matches()) {
                items.add(token);
            }
        }
        return items;
    }
}
