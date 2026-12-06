package top.minesunshineone.hyperprotect.integration.craftengine;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Immutable, lock-free snapshot of CraftEngine loaded IDs, client translation keys,
 * Simplified Chinese display names, and normalized reverse Chinese alias mappings.
 *
 * <p>Rebuilt atomically on {@code CraftEngineReloadEvent}; zero {@code net.momirealms.*} imports.
 */
public final class CraftEngineLocaleSnapshot {

    public static final String AMBIGUOUS_SENTINEL = "\0AMBIGUOUS";
    public static final CraftEngineLocaleSnapshot EMPTY = new CraftEngineLocaleSnapshot(
            Collections.emptyMap(),
            Collections.emptyMap(),
            Collections.emptyMap(),
            Collections.emptySet(),
            Collections.emptySet());

    private static final Pattern MINIMESSAGE_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern HEX_LEGACY_PATTERN = Pattern.compile("(?i)[§&]x([§&][0-9a-f]){6}");
    private static final Pattern LEGACY_CODE_PATTERN = Pattern.compile("(?i)[§&][0-9a-fk-or]");

    private final Map<String, String> idToClientKey;
    private final Map<String, String> idToZhName;
    private final Map<String, String> zhNameToId;
    private final Set<String> loadedIds;
    private final Set<String> chineseNames;

    public CraftEngineLocaleSnapshot(
            Map<String, String> idToClientKey,
            Map<String, String> idToZhName,
            Map<String, String> zhNameToId,
            Set<String> loadedIds,
            Set<String> chineseNames) {
        this.idToClientKey = idToClientKey == null || idToClientKey.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new HashMap<>(idToClientKey));
        this.idToZhName = idToZhName == null || idToZhName.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new HashMap<>(idToZhName));
        this.zhNameToId = zhNameToId == null || zhNameToId.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new HashMap<>(zhNameToId));
        this.loadedIds = loadedIds == null || loadedIds.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(loadedIds));
        this.chineseNames = chineseNames == null || chineseNames.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(chineseNames));
    }

    public static Builder builder() {
        return new Builder();
    }

    public String getClientTranslationKey(String normalizedId) {
        if (normalizedId == null || normalizedId.isEmpty()) {
            return null;
        }
        return idToClientKey.get(normalizedId.toLowerCase(Locale.ROOT));
    }

    public String getChineseName(String normalizedId) {
        if (normalizedId == null || normalizedId.isEmpty()) {
            return null;
        }
        return idToZhName.get(normalizedId.toLowerCase(Locale.ROOT));
    }

    public String resolveChineseAlias(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String key = normalizeAliasKey(input);
        if (key.isEmpty()) {
            return null;
        }
        String resolved = zhNameToId.get(key);
        if (resolved == null || AMBIGUOUS_SENTINEL.equals(resolved)) {
            return null;
        }
        return resolved;
    }

    public boolean containsLoadedId(String normalizedId) {
        if (normalizedId == null || normalizedId.isEmpty()) {
            return false;
        }
        return loadedIds.contains(normalizedId.toLowerCase(Locale.ROOT));
    }

    public Set<String> loadedIds() {
        return loadedIds;
    }

    public Set<String> chineseNames() {
        return chineseNames;
    }

    public Map<String, String> idToClientKey() {
        return idToClientKey;
    }

    public Map<String, String> idToZhName() {
        return idToZhName;
    }

    public static String normalizeAliasKey(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /**
     * Strips MiniMessage tags (e.g. {@code <gold>}, {@code <!i>}, {@code <#ffaa00>}) and legacy
     * {@code §}/{@code &} color codes, returning clean plain display text or {@code null} if blank.
     */
    public static String stripFormatting(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String s = MINIMESSAGE_TAG_PATTERN.matcher(raw).replaceAll("");
        s = HEX_LEGACY_PATTERN.matcher(s).replaceAll("");
        s = LEGACY_CODE_PATTERN.matcher(s).replaceAll("");
        s = s.trim();
        return s.isEmpty() ? null : s;
    }

    public static final class Builder {
        private final Map<String, String> idToClientKey = new HashMap<>();
        private final Map<String, String> idToZhName = new HashMap<>();
        private final Map<String, String> zhNameToId = new HashMap<>();
        private final Set<String> loadedIds = new LinkedHashSet<>();

        public Builder registerId(String id) {
            if (id != null && !id.isEmpty()) {
                loadedIds.add(id.toLowerCase(Locale.ROOT));
            }
            return this;
        }

        public Builder putClientKey(String id, String clientKey) {
            if (id != null && !id.isEmpty() && clientKey != null && !clientKey.isEmpty()) {
                String normalizedId = id.toLowerCase(Locale.ROOT);
                loadedIds.add(normalizedId);
                idToClientKey.putIfAbsent(normalizedId, clientKey);
            }
            return this;
        }

        public Builder putChineseName(String id, String zhName) {
            if (id == null || id.isEmpty() || zhName == null) {
                return this;
            }
            String clean = stripFormatting(zhName);
            if (clean == null || clean.isEmpty()) {
                return this;
            }
            String normalizedId = id.toLowerCase(Locale.ROOT);
            loadedIds.add(normalizedId);
            if (idToZhName.putIfAbsent(normalizedId, clean) == null) {
                registerReverseAlias(clean, normalizedId);
            }
            return this;
        }

        public Builder registerReverseAlias(String displayName, String normalizedId) {
            String key = normalizeAliasKey(displayName);
            if (key.isEmpty()) {
                return this;
            }
            zhNameToId.merge(key, normalizedId, (existing, incoming) ->
                    existing.equals(incoming) ? existing : AMBIGUOUS_SENTINEL);
            return this;
        }

        public String getChineseName(String id) {
            return id == null ? null : idToZhName.get(id.toLowerCase(Locale.ROOT));
        }

        public String getClientKey(String id) {
            return id == null ? null : idToClientKey.get(id.toLowerCase(Locale.ROOT));
        }

        public CraftEngineLocaleSnapshot build() {
            Set<String> uniqueChineseNames = new LinkedHashSet<>();
            for (Map.Entry<String, String> entry : idToZhName.entrySet()) {
                String name = entry.getValue();
                String aliasKey = normalizeAliasKey(name);
                String mapped = zhNameToId.get(aliasKey);
                if (mapped != null && !AMBIGUOUS_SENTINEL.equals(mapped)) {
                    uniqueChineseNames.add(name);
                }
            }
            return new CraftEngineLocaleSnapshot(idToClientKey, idToZhName, zhNameToId, loadedIds, uniqueChineseNames);
        }
    }
}
