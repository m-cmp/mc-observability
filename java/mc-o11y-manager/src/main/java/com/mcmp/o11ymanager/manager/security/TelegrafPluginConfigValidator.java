package com.mcmp.o11ymanager.manager.security;

import com.mcmp.o11ymanager.manager.enums.ResponseCode;
import com.mcmp.o11ymanager.manager.exception.config.TelegrafConfigException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Validates Telegraf plugin configuration payloads submitted via monitoring item APIs to prevent
 * TOML section injection (e.g., [[inputs.exec]], [[processors.starlark]]) and dangerous key
 * injection (e.g., bin_path, commands, command) that could execute arbitrary commands on target
 * VMs.
 */
@Component
public class TelegrafPluginConfigValidator {

    private static final int MAX_CONFIG_BYTES = 16 * 1024;

    private static final Pattern PLUGIN_ID_PATTERN =
            Pattern.compile("^\\[\\[inputs\\.([a-z0-9_]+)]]$");

    private static final Pattern BARE_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9_]+$");

    private static final Pattern NUMBER_PATTERN =
            Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");

    private static final Set<String> ALLOWED_PLUGINS =
            Set.of(
                    "cpu",
                    "disk",
                    "diskio",
                    "mem",
                    "net",
                    "processes",
                    "procstat",
                    "swap",
                    "system",
                    "nvidia_smi",
                    "nvidia_gpm");

    private static final Set<String> COMMON_ALLOWED_KEYS =
            Set.of(
                    "interval",
                    "precision",
                    "collection_jitter",
                    "collection_offset",
                    "name_override",
                    "name_prefix",
                    "name_suffix",
                    "namepass",
                    "namedrop",
                    "fieldinclude",
                    "fieldexclude",
                    "fieldpass",
                    "fielddrop",
                    "taginclude",
                    "tagexclude",
                    "metric_version",
                    "startup_error_behavior");

    private static final Map<String, Set<String>> PLUGIN_ALLOWED_KEYS =
            Map.ofEntries(
                    Map.entry(
                            "cpu",
                            Set.of(
                                    "percpu",
                                    "totalcpu",
                                    "collect_cpu_time",
                                    "report_active",
                                    "core_tags")),
                    Map.entry("disk", Set.of("ignore_fs", "ignore_mount_opts", "mount_points")),
                    Map.entry(
                            "diskio",
                            Set.of(
                                    "devices",
                                    "device_tags",
                                    "name_templates",
                                    "skip_serial_number")),
                    Map.entry("mem", Set.of()),
                    Map.entry("net", Set.of("interfaces", "ignore_protocol_stats")),
                    Map.entry("processes", Set.of("force_refresh_interval")),
                    Map.entry(
                            "procstat",
                            Set.of(
                                    "properties",
                                    "tag_with",
                                    "pattern",
                                    "process_name",
                                    "user",
                                    "systemd_unit",
                                    "cgroup",
                                    "cmdline_tag",
                                    "pid_tag")),
                    Map.entry("swap", Set.of()),
                    Map.entry("system", Set.of()),
                    Map.entry("nvidia_smi", Set.of("timeout")),
                    Map.entry("nvidia_gpm", Set.of("sample_interval")));

    private static final Set<String> PROCSTAT_FILTER_ALLOWED_KEYS =
            Set.of("name", "patterns", "users", "systemd_units", "cgroups", "recursion_depth");

    private static final Set<String> BLOCKED_KEYS =
            Set.of(
                    "command",
                    "commands",
                    "bin_path",
                    "script",
                    "scripts",
                    "source",
                    "exec",
                    "execd",
                    "use_sudo",
                    "sudo",
                    "file",
                    "files",
                    "shell",
                    "args",
                    "arguments",
                    "program",
                    "binary",
                    "executable",
                    "startup_script",
                    "pid_finder",
                    "exe");

    private enum SectionState {
        TOP_LEVEL,
        TAG_FILTER,
        PROCSTAT_FILTER
    }

    /**
     * Performs a plugin-independent fail-fast validation on the Base64-encoded config payload
     * before any remote VM operation.
     */
    public void validateRawConfig(String base64Config) {
        String decoded = decodeBase64(base64Config);
        if (decoded.isEmpty()) {
            return;
        }
        validateLines(decoded, null);
    }

    /**
     * Validates both the target plugin ID and its Base64-encoded TOML configuration against the
     * allowlist, returning the normalized decoded TOML string.
     */
    public String validateAndDecode(String pluginId, String base64Config) {
        String pluginName = extractAllowedPluginName(pluginId);
        String decoded = decodeBase64(base64Config);
        if (decoded.isEmpty()) {
            return "";
        }
        validateLines(decoded, pluginName);
        return decoded;
    }

    public String extractAllowedPluginName(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            throw badRequest("Plugin ID must not be empty.");
        }
        Matcher matcher = PLUGIN_ID_PATTERN.matcher(pluginId.trim());
        if (!matcher.matches()) {
            throw badRequest("Unsupported Telegraf plugin ID: " + pluginId);
        }
        String pluginName = matcher.group(1);
        if (!ALLOWED_PLUGINS.contains(pluginName)) {
            throw badRequest("Telegraf plugin is not allowed: " + pluginId);
        }
        return pluginName;
    }

    private String decodeBase64(String base64Config) {
        if (base64Config == null || base64Config.isBlank()) {
            return "";
        }
        byte[] decodedBytes;
        try {
            decodedBytes = Base64.getDecoder().decode(base64Config.trim());
        } catch (IllegalArgumentException e) {
            throw badRequest("Invalid Base64 encoding in pluginConfig.");
        }
        if (decodedBytes.length > MAX_CONFIG_BYTES) {
            throw badRequest("Telegraf pluginConfig exceeds maximum allowed size.");
        }

        String decoded = new String(decodedBytes, StandardCharsets.UTF_8);
        if (decoded.contains("\"\"\"") || decoded.contains("'''")) {
            throw badRequest("Multiline TOML strings are not permitted in pluginConfig.");
        }
        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if (c == '\0' || (c < 0x20 && c != '\n' && c != '\r' && c != '\t') || c == 0x7f) {
                throw badRequest("Control characters are not permitted in pluginConfig.");
            }
        }
        return decoded.replace("\r\n", "\n").replace("\r", "\n");
    }

    private void validateLines(String decoded, String expectedPluginName) {
        SectionState state = SectionState.TOP_LEVEL;
        String[] lines = decoded.split("\n", -1);

        for (int idx = 0; idx < lines.length; idx++) {
            String trimmed = lines[idx].trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }

            if (trimmed.startsWith("[")) {
                state = validateSubtableHeader(trimmed, expectedPluginName);
                continue;
            }

            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                throw badRequest("Invalid TOML statement at line " + (idx + 1) + ".");
            }

            String key = trimmed.substring(0, eq).trim();
            String rawValue = trimmed.substring(eq + 1).trim();

            if (!BARE_KEY_PATTERN.matcher(key).matches()) {
                throw badRequest("Invalid or dotted TOML key '" + key + "' is not allowed.");
            }

            String lowerKey = key.toLowerCase();
            if (BLOCKED_KEYS.contains(lowerKey)) {
                throw badRequest("Configuration key '" + key + "' is not permitted.");
            }

            validateKeyForSection(lowerKey, state, expectedPluginName);
            validateSingleLineValue(rawValue, idx + 1);
        }
    }

    private SectionState validateSubtableHeader(String header, String expectedPluginName) {
        String headerWithoutComment = stripTrailingComment(header).trim();
        if (expectedPluginName != null) {
            if (headerWithoutComment.equals("[inputs." + expectedPluginName + ".tagdrop]")
                    || headerWithoutComment.equals("[inputs." + expectedPluginName + ".tagpass]")
                    || headerWithoutComment.equals("[inputs." + expectedPluginName + ".tags]")) {
                return SectionState.TAG_FILTER;
            }
            if ("procstat".equals(expectedPluginName)
                    && headerWithoutComment.equals("[[inputs.procstat.filter]]")) {
                return SectionState.PROCSTAT_FILTER;
            }
            throw badRequest(
                    "Unauthorized TOML section header '"
                            + headerWithoutComment
                            + "' for plugin '"
                            + expectedPluginName
                            + "'.");
        }

        // Plugin-independent pre-validation: only allow known safe subtables of allowed plugins.
        if (headerWithoutComment.equals("[[inputs.procstat.filter]]")) {
            return SectionState.PROCSTAT_FILTER;
        }
        for (String plugin : ALLOWED_PLUGINS) {
            if (headerWithoutComment.equals("[inputs." + plugin + ".tagdrop]")
                    || headerWithoutComment.equals("[inputs." + plugin + ".tagpass]")
                    || headerWithoutComment.equals("[inputs." + plugin + ".tags]")) {
                return SectionState.TAG_FILTER;
            }
        }
        throw badRequest("Unauthorized TOML section header: " + headerWithoutComment);
    }

    private void validateKeyForSection(
            String lowerKey, SectionState state, String expectedPluginName) {
        if (state == SectionState.TAG_FILTER) {
            return;
        }
        if (state == SectionState.PROCSTAT_FILTER) {
            if (!PROCSTAT_FILTER_ALLOWED_KEYS.contains(lowerKey)) {
                throw badRequest(
                        "Key '" + lowerKey + "' is not allowed inside [[inputs.procstat.filter]].");
            }
            return;
        }
        if (expectedPluginName == null) {
            // Raw pre-check allows any key in common or any allowed plugin set.
            if (COMMON_ALLOWED_KEYS.contains(lowerKey)) {
                return;
            }
            for (Set<String> keys : PLUGIN_ALLOWED_KEYS.values()) {
                if (keys.contains(lowerKey)) {
                    return;
                }
            }
            throw badRequest("Configuration key '" + lowerKey + "' is not allowed.");
        }

        Set<String> pluginKeys = PLUGIN_ALLOWED_KEYS.getOrDefault(expectedPluginName, Set.of());
        if (!COMMON_ALLOWED_KEYS.contains(lowerKey) && !pluginKeys.contains(lowerKey)) {
            throw badRequest(
                    "Configuration key '"
                            + lowerKey
                            + "' is not allowed for plugin '"
                            + expectedPluginName
                            + "'.");
        }
    }

    private void validateSingleLineValue(String rawValue, int lineNumber) {
        String value = stripTrailingComment(rawValue).trim();
        if (value.isEmpty()) {
            throw badRequest("Empty TOML value at line " + lineNumber + ".");
        }
        if (isScalarValue(value)) {
            return;
        }
        if (value.startsWith("[") && value.endsWith("]")) {
            validateArrayValue(value.substring(1, value.length() - 1).trim(), lineNumber);
            return;
        }
        throw badRequest("Unsupported or multi-line TOML value at line " + lineNumber + ".");
    }

    private void validateArrayValue(String inner, int lineNumber) {
        if (inner.isEmpty()) {
            return;
        }
        int i = 0;
        int len = inner.length();
        while (i < len) {
            while (i < len && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            char c = inner.charAt(i);
            if (c == '"') {
                i = consumeDoubleQuoted(inner, i, lineNumber);
            } else if (c == '\'') {
                i = consumeSingleQuoted(inner, i, lineNumber);
            } else {
                while (i < len && inner.charAt(i) != ',') {
                    i++;
                }
                String token = inner.substring(start, i).trim();
                if (!isUnquotedScalar(token)) {
                    throw badRequest("Invalid array element at line " + lineNumber + ".");
                }
            }
            while (i < len && Character.isWhitespace(inner.charAt(i))) {
                i++;
            }
            if (i < len) {
                if (inner.charAt(i) != ',') {
                    throw badRequest("Expected ',' in array at line " + lineNumber + ".");
                }
                i++;
            }
        }
    }

    private boolean isScalarValue(String value) {
        if (isUnquotedScalar(value)) {
            return true;
        }
        if (value.startsWith("\"")) {
            return consumeDoubleQuoted(value, 0, -1) == value.length();
        }
        if (value.startsWith("'")) {
            return consumeSingleQuoted(value, 0, -1) == value.length();
        }
        return false;
    }

    private boolean isUnquotedScalar(String token) {
        return "true".equals(token)
                || "false".equals(token)
                || NUMBER_PATTERN.matcher(token).matches();
    }

    private int consumeDoubleQuoted(String s, int start, int lineNumber) {
        int i = start + 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\') {
                i += 2;
                continue;
            }
            if (c == '"') {
                return i + 1;
            }
            i++;
        }
        throw badRequest(
                "Unclosed double-quoted TOML string"
                        + (lineNumber > 0 ? " at line " + lineNumber : "")
                        + ".");
    }

    private int consumeSingleQuoted(String s, int start, int lineNumber) {
        int i = start + 1;
        while (i < s.length()) {
            if (s.charAt(i) == '\'') {
                return i + 1;
            }
            i++;
        }
        throw badRequest(
                "Unclosed single-quoted TOML string"
                        + (lineNumber > 0 ? " at line " + lineNumber : "")
                        + ".");
    }

    private String stripTrailingComment(String s) {
        boolean inDouble = false;
        boolean inSingle = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inDouble) {
                if (c == '\\' && i + 1 < s.length()) {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
            } else if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
            } else {
                if (c == '"') {
                    inDouble = true;
                } else if (c == '\'') {
                    inSingle = true;
                } else if (c == '#') {
                    return s.substring(0, i);
                }
            }
        }
        return s;
    }

    private static TelegrafConfigException badRequest(String message) {
        return new TelegrafConfigException(ResponseCode.BAD_REQUEST, message);
    }
}
