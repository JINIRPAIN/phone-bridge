package com.phonebridge.agent;

/**
 * Pure-Java helpers for the in-app bridge links and the permanent MCP
 * connection config («الخطوة 4» card). No Android dependencies so the
 * config generation can be unit-tested offline.
 *
 * The generated JSON is meant to be pasted ONCE into the agent's global
 * MCP config (~/.gemini/config/mcp_config.json), so phone-bridge is
 * available in every new conversation instead of being re-added per
 * session. The pb_ key is only ever held in memory by the UI; this
 * helper never stores or logs it.
 */
public final class McpConfigHelper {

    public static final String PLACEHOLDER_KEY = "pb_YOUR_KEY";

    private McpConfigHelper() {}

    /** Trims whitespace and strips trailing slashes. Null becomes "". */
    public static String normalizeServerUrl(String serverUrl) {
        if (serverUrl == null) return "";
        String url = serverUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    /** Dashboard (cloud bridge) URL for the given server URL. */
    public static String dashboardUrl(String serverUrl) {
        return normalizeServerUrl(serverUrl);
    }

    /** Streamable HTTP MCP endpoint URL for the given server URL. */
    public static String mcpUrl(String serverUrl) {
        String base = normalizeServerUrl(serverUrl);
        if (base.isEmpty()) return "";
        if (base.endsWith("/mcp")) return base;
        return base + "/mcp";
    }

    /** True when the user actually entered a key (not blank/placeholder). */
    public static boolean hasRealKey(String apiKey) {
        return apiKey != null
                && !apiKey.trim().isEmpty()
                && !PLACEHOLDER_KEY.equals(apiKey.trim());
    }

    /**
     * Pretty-printed mcp_config.json content registering phone-bridge as
     * a remote MCP server. Uses the entered key when present, otherwise
     * the pb_YOUR_KEY placeholder.
     */
    public static String buildMcpConfigJson(String serverUrl, String apiKey) {
        String key = hasRealKey(apiKey) ? apiKey.trim() : PLACEHOLDER_KEY;
        return "{\n"
                + "  \"mcpServers\": {\n"
                + "    \"phone-bridge\": {\n"
                + "      \"serverUrl\": \"" + jsonEscape(mcpUrl(serverUrl)) + "\",\n"
                + "      \"headers\": {\n"
                + "        \"Authorization\": \"Bearer " + jsonEscape(key) + "\"\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "}";
    }

    /** Minimal JSON string escaping (quotes, backslash, control chars). */
    public static String jsonEscape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
            }
        }
        return out.toString();
    }
}
