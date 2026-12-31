package dev.soramc.sorapaper.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Early-boot configuration loader for SoraPaper.
 *
 * <p>Must be invoked from {@code net.minecraft.server.Main#main} <em>before</em>
 * {@code Bootstrap.bootStrap()} so that {@link SoraStaticConfig}'s {@code public static final}
 * constants are initialized from {@code config/sorapaper.yml} before any Minecraft class touches
 * them (enabling HotSpot C2 constant folding and dead-branch elimination).</p>
 */
public final class SoraConfigBootstrap {
    public static final String CONFIG_PATH_PROPERTY = "sorapaper.config";
    public static final String DEFAULT_CONFIG_PATH = "config/sorapaper.yml";

    private static final Logger LOGGER = LoggerFactory.getLogger("SoraPaperConfig");

    private static volatile boolean loaded = false;
    private static volatile boolean loadedBeforeBootstrap = false;
    private static volatile Path activeConfigPath = resolveConfiguredPath();
    private static volatile Map<String, Object> rootMap = Collections.emptyMap();

    private SoraConfigBootstrap() {
    }

    /**
     * Marks that early bootstrap initialization completed before Minecraft's {@code Bootstrap.bootStrap()}.
     */
    public static synchronized void initBeforeMinecraftBootstrap() {
        ensureLoaded();
        loadedBeforeBootstrap = true;
        SoraRuntimeConfig.reloadFromBootstrap();
        SoraWorldConfig.reloadAll();
    }

    public static boolean wasLoadedBeforeBootstrap() {
        return loadedBeforeBootstrap;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static Path getConfigPath() {
        return activeConfigPath;
    }

    /**
     * Ensures configuration is loaded at least once from the active config path.
     * Writes a fully commented default {@code config/sorapaper.yml} if it does not yet exist.
     */
    public static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (SoraConfigBootstrap.class) {
            if (loaded) {
                return;
            }
            loadInternal(resolveConfiguredPath(), true);
        }
    }

    /**
     * Reloads runtime configuration from disk. Does not alter {@link SoraStaticConfig}
     * {@code static final} fields, which require a server restart.
     *
     * @return {@code true} if the YAML file loaded cleanly; {@code false} if parsing/I/O failed
     *         (in which case the previous live configuration is preserved untouched).
     */
    public static synchronized boolean reload() {
        Path path = activeConfigPath != null ? activeConfigPath : resolveConfiguredPath();
        boolean ok = loadInternal(path, true, true);
        if (!ok) {
            return false;
        }
        SoraRuntimeConfig.reloadFromBootstrap();
        SoraWorldConfig.reloadAll();
        return true;
    }

    /**
     * Loads configuration from an explicit path (used by CLI overrides and unit tests).
     */
    public static synchronized boolean loadFromPath(final Path configPath, final boolean createIfMissing) {
        boolean ok = loadInternal(configPath, createIfMissing, false);
        SoraRuntimeConfig.reloadFromBootstrap();
        SoraWorldConfig.reloadAll();
        return ok;
    }

    /**
     * Resets bootstrap state for isolated unit tests.
     */
    public static synchronized void resetForTesting() {
        loaded = false;
        loadedBeforeBootstrap = false;
        activeConfigPath = resolveConfiguredPath();
        rootMap = Collections.emptyMap();
    }

    private static Path resolveConfiguredPath() {
        String prop = System.getProperty(CONFIG_PATH_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            return Paths.get(prop.trim());
        }
        return Paths.get(DEFAULT_CONFIG_PATH);
    }

    private static boolean loadInternal(final Path configPath, final boolean createIfMissing) {
        return loadInternal(configPath, createIfMissing, false);
    }

    @SuppressWarnings("unchecked")
    private static boolean loadInternal(final Path configPath, final boolean createIfMissing, final boolean preserveExistingOnError) {
        activeConfigPath = configPath;
        try {
            if (createIfMissing && !Files.exists(configPath)) {
                Path parent = configPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(configPath, DEFAULT_YAML_CONTENT, StandardCharsets.UTF_8);
                LOGGER.info("Created default SoraPaper configuration at {}", configPath.toAbsolutePath());
            }

            if (Files.exists(configPath)) {
                Yaml yaml = new Yaml();
                try (InputStream in = Files.newInputStream(configPath)) {
                    Object parsed = yaml.load(in);
                    if (parsed == null) {
                        rootMap = Collections.emptyMap();
                    } else if (parsed instanceof Map<?, ?> map) {
                        rootMap = deepCopyStringMap((Map<Object, Object>) map);
                    } else {
                        LOGGER.error("Invalid SoraPaper configuration root in {} (expected YAML mapping, got {}); {}",
                            configPath, parsed.getClass().getSimpleName(),
                            preserveExistingOnError ? "preserving previous live configuration" : "falling back to defaults");
                        if (!preserveExistingOnError) {
                            rootMap = Collections.emptyMap();
                        }
                        loaded = true;
                        return false;
                    }
                }
            } else {
                rootMap = Collections.emptyMap();
            }
            loaded = true;
            return true;
        } catch (IOException | RuntimeException ex) {
            LOGGER.error("Failed to load SoraPaper configuration from {}; {}",
                configPath,
                preserveExistingOnError ? "preserving previous live configuration" : "falling back to defaults",
                ex);
            if (!preserveExistingOnError) {
                rootMap = Collections.emptyMap();
            }
            loaded = true;
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyStringMap(final Map<Object, Object> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> entry : source.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                copy.put(key, deepCopyStringMap((Map<Object, Object>) nested));
            } else if (value instanceof List<?> list) {
                copy.put(key, Collections.unmodifiableList(new ArrayList<>(list)));
            } else {
                copy.put(key, value);
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    public static boolean hasKey(final String path) {
        ensureLoaded();
        return lookupRaw(path) != null;
    }

    private static Object lookupRaw(final String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        String[] segments = path.split("\\.");
        Object current = rootMap;
        for (String segment : segments) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    public static boolean getBool(final String path, final boolean defaultValue) {
        ensureLoaded();
        return coerceBool(lookupRaw(path), defaultValue);
    }

    public static int getInt(final String path, final int defaultValue) {
        ensureLoaded();
        return coerceInt(lookupRaw(path), defaultValue);
    }

    public static double getDouble(final String path, final double defaultValue) {
        ensureLoaded();
        return coerceDouble(lookupRaw(path), defaultValue);
    }

    public static String getString(final String path, final String defaultValue) {
        ensureLoaded();
        return coerceString(lookupRaw(path), defaultValue);
    }

    public static List<String> getStringList(final String path, final List<String> defaultValue) {
        ensureLoaded();
        return coerceStringList(lookupRaw(path), defaultValue);
    }

    /**
     * Reads an integer configuration value, clamps it to {@code [min, max]}, and rounds up to the
     * nearest power of two (clamped to {@code max}).
     */
    public static int getPowerOfTwo(final String path, final int defaultValue, final int min, final int max) {
        int raw = getInt(path, defaultValue);
        return clampPowerOfTwo(raw, min, max);
    }

    public static int clampPowerOfTwo(final int raw, final int min, final int max) {
        int lower = Math.max(1, min);
        int upper = Math.max(lower, max);
        int clamped = Math.max(lower, Math.min(upper, raw));
        if ((clamped & (clamped - 1)) == 0) {
            return clamped;
        }
        int highest = Integer.highestOneBit(clamped);
        int next = highest << 1;
        if (next > 0 && next <= upper) {
            return next;
        }
        return highest >= lower ? highest : lower;
    }

    public static boolean getWorldBool(final String worldName, final String relativePath, final boolean fallback) {
        ensureLoaded();
        Object override = lookupWorldOverride(worldName, relativePath);
        return override != null ? coerceBool(override, fallback) : fallback;
    }

    public static int getWorldInt(final String worldName, final String relativePath, final int fallback) {
        ensureLoaded();
        Object override = lookupWorldOverride(worldName, relativePath);
        return override != null ? coerceInt(override, fallback) : fallback;
    }

    public static double getWorldDouble(final String worldName, final String relativePath, final double fallback) {
        ensureLoaded();
        Object override = lookupWorldOverride(worldName, relativePath);
        return override != null ? coerceDouble(override, fallback) : fallback;
    }

    public static String getWorldString(final String worldName, final String relativePath, final String fallback) {
        ensureLoaded();
        Object override = lookupWorldOverride(worldName, relativePath);
        return override != null ? coerceString(override, fallback) : fallback;
    }

    public static List<String> getWorldStringList(
        final String worldName,
        final String relativePath,
        final List<String> fallback
    ) {
        ensureLoaded();
        Object override = lookupWorldOverride(worldName, relativePath);
        return override != null ? coerceStringList(override, fallback) : fallback;
    }

    public static boolean hasWorldOverride(final String worldName, final String relativePath) {
        ensureLoaded();
        return lookupWorldOverride(worldName, relativePath) != null;
    }

    private static Object lookupWorldOverride(final String worldName, final String relativePath) {
        if (worldName == null || worldName.isEmpty() || relativePath == null || relativePath.isEmpty()) {
            return null;
        }
        Object worldsObj = rootMap.get("worlds");
        if (!(worldsObj instanceof Map<?, ?> worldsMap)) {
            return null;
        }
        Object worldSection = worldsMap.get(worldName);
        if (worldSection == null) {
            String lower = worldName.toLowerCase(Locale.ROOT);
            if (!lower.equals(worldName)) {
                worldSection = worldsMap.get(lower);
            }
        }
        if (!(worldSection instanceof Map<?, ?>)) {
            return null;
        }
        return lookupFromNode(worldSection, relativePath);
    }

    private static Object lookupFromNode(final Object startNode, final String relativePath) {
        String[] segments = relativePath.split("\\.");
        Object current = startNode;
        for (String segment : segments) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private static boolean coerceBool(final Object value, final boolean defaultValue) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String trimmed = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(trimmed) || "yes".equals(trimmed) || "on".equals(trimmed)) {
                return true;
            }
            if ("false".equals(trimmed) || "no".equals(trimmed) || "off".equals(trimmed)) {
                return false;
            }
        }
        return defaultValue;
    }

    private static int coerceInt(final Object value, final int defaultValue) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static double coerceDouble(final Object value, final double defaultValue) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static String coerceString(final Object value, final String defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        return String.valueOf(value);
    }

    private static List<String> coerceStringList(final Object value, final List<String> defaultValue) {
        if (value instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) {
                        out.add(s);
                    }
                }
            }
            return Collections.unmodifiableList(out);
        }
        return defaultValue;
    }

    public static String defaultYamlContent() {
        return DEFAULT_YAML_CONTENT;
    }

    private static final String DEFAULT_YAML_CONTENT = """
        # SoraPaper Configuration (Minecraft 26.2 / Java 25)
        # Default preset tuned for 7-thread / 20 GB proxy-backed server (scales cleanly to 500+ players).
        # Static optimization flags are loaded before Bootstrap.bootStrap() for HotSpot C2 constant folding
        # and require a server restart to take effect. Runtime/world values support /sorapaper reload.
        config-version: 1

        deployment:
          # "proxy" (behind Velocity/Bungee: backend network-compression-threshold: -1 recommended)
          # "standalone" (direct player connections: native libdeflate compression enabled)
          mode: proxy
          # Local Bedrock detection via Floodgate UUID prefix (zero proxy roundtrip)
          bedrock-uuid-prefix: "00000000-0000-0000-"

        threads:
          # 0 (or omitted) = auto-size from physical cores with anti-oversubscription caps; >0 = explicit count
          moonrise-io: 1
          moonrise-worker: 2          # Preset pins 2 for 7t hosts; set 0 (or omit) to auto-size, or 4 on 16c/500p
          netty-io: 2                 # Preset pins 2 for 7t proxy; set 0 (or omit) to auto-size, or 4-8 standalone/500p
          async-mob-spawning: 1       # Read-only informational value: mob-spawn async executor is always a single background worker
          async-pathfinding: 1        # Scale 500p: 2-4
          async-entity-tracker: 2     # Scale 500p: 3-4 (used only when async.entity-tracker.enabled=true)
          parallel-world-ticking: 2   # Enable only with >=2 evenly loaded worlds

        opt:
          skip-delta-distance-check: true
          lithium-sleeping-block-entities: true
          hopper-full-push-cooldown-ticks: 0   # 0 = off (Lithium Sleeping BE active; push-only, never blocks suckInItems)
          optimize-mob-spawning-chunks: true   # Set false to restore strict vanilla Paper chunkMap.collectSpawningChunks order for mob farms
          mutable-blockpos-random-tick: false  # Off by default to avoid aliasing with datapacks/NMS
          c2me-density-compiler: true
          path-type-cache-size: 32768          # Power of two [4096..65536]
          faster-random:
            enabled: true
            use-for-worldgen: false            # Preserve vanilla worldgen seed parity
          simd-vector-api: false               # Opt-in JDK 25 IntVector SIMD for MapPalette / CraftMapColorCache (requires AVX2/AVX-512 + --add-modules=jdk.incubator.vector)

        ai:
          dab:
            enabled: true
            start-distance: 12
            max-tick-freq: 20
            activation-dist-mod: 8
            dont-enable-if-in-water: true
            exempt-named-and-pdc-entities: true # Protects EliteMobs / MythicMobs / SoraPet
            blacklisted-entities:
              - minecraft:allay                # Required to protect Allay item sorters
              - minecraft:villager
              - minecraft:axolotl
              - minecraft:hoglin
              - minecraft:zombified_piglin
              - minecraft:goat
              - minecraft:warden               # Boss Brain AI (sonic boom / sniffing)
              - minecraft:copper_golem         # 26.2 Brain item sorter
              - minecraft:creaking             # 32-block stare-freeze Brain AI
              - minecraft:breeze               # Trial Chamber Brain combat mob

        async:
          mob-spawning:
            enabled: true                      # Requires paper-world-defaults per-player-mob-spawns: true
          pathfinding:
            enabled: false                     # Enable on large servers when Spark shows pathing >8%
            queue-size: 256                    # Scale 500p: 512
            reject-policy: CALLER_RUNS         # CALLER_RUNS enforced (FLUSH_ALL causes MSPT spikes)
            min-async-distance: 8              # Paths <= 8 blocks run sync using 32K PathTypeCache
            max-visited-nodes: 200
          entity-tracker:
            enabled: false                     # Full post-entity barrier + FIFO + Citizens auto-compat (opt-in)
            queue-size: 1024
            tick-end-timeout-ms: 5000
            protocol-lib-bundle-fix: false
          parallel-world-ticking:
            enabled: false                     # Full bounded timeout + Watchdog + per-world MSPT (opt-in)
            timeout-ms: 30000
            unsafe-read-policy: STRICT         # STRICT recommended; BUFFERED risks cross-world plugin dupes

        network:
          priority-flush:
            enabled: true                      # Immediate flush for PvP/Ping/TP/BlockAck/Container
          lazy-execute-non-flush: true         # Use Netty SingleThreadEventLoop#lazyExecute for batched packets (set false if using ProtocolLib)
          io-uring:
            enabled: false                     # epoll default; requires use-native-transport=true AND network-compression-threshold=-1 (auto-falls back to epoll otherwise)
          standalone-compression-threshold: 256
          standalone-compression-level: 4

        fps:
          reduce-useless-packets:
            enabled: true                      # Safe trio only (0016 + 0241 + Sakura 0007); never drops Player pos/rot
          tracking-range:
            # -1 = inherit from spigot.yml (Paper default: players=128, projectiles/other=64, monsters/animals=48, display=128)
            # Only decoration and items are dynamically scaled by adaptive-scaler under high MSPT.
            players: -1
            projectiles: -1
            monsters: -1
            animals: -1
            display: -1
            decoration: 32                     # ArmorStand, ItemFrame, Painting, Marker (-1 to inherit spigot.yml misc)
            items: 28                          # ItemEntity, ExperienceOrb (-1 to inherit spigot.yml misc)
          chunk-caps:
            # Increase or set -1 if map-art plugins (e.g. SoraDraw) place >128 non-PDC ItemFrames in one chunk
            item-frame: 128
            armor-stand: 96
            falling-block: 64                  # Throttles concurrent falling entities & reschedules block ticks (zero floating sand/gravel)
            # -1 disables BlockEntity caps to protect survival storage rooms & Litematica
            chest: -1
            sign: -1
            banner: -1
            exempt-foreign-pdc: true
          chunk-resend:
            enabled: true
            block-change-threshold: 512        # >=512 block changes/chunk/tick -> Anti-Xray-filtered full chunk resend
          particle-throttle:
            enabled: true
            full-fidelity-distance: 16.0
            hard-cap-distance: 32.0
            max-per-tick-java: 60
            max-per-tick-bedrock: 30           # Applied automatically for Floodgate UUID prefix
            exempt-particles:
              - minecraft:dragon_breath
              - minecraft:sonic_boom

        adaptive-scaler:
          enabled: true
          observe-only: true                   # Collect p50/p95/p99 & NORMAL/DEGRADED/RECOVERING telemetry without mutating world settings; set false to enforce
          check-interval-ticks: 100
          degrade-mspt: 38.0
          degrade-p95-mspt: 48.0
          degrade-p99-mspt: 65.0               # <= 0 disables p99 spike trigger
          recover-mspt: 28.0
          recover-p95-mspt: 36.0
          recover-p99-mspt: 45.0               # <= 0 disables p99 recovery gate
          degrade-cooldown-seconds: 10
          recover-cooldown-seconds: 45
          revert-increase-if-overloaded: true
          use-per-world-mspt: true
          tracking-scale:
            enabled: true
            min-multiplier: 0.65
            step-down: 0.10
            step-up: 0.05
          simulation-distance:
            enabled: false                     # Explicit opt-in so sim-distance is never reduced silently (protects farms & PvP)
            min: 3
            max: -1                            # -1 = auto-detect each world's server.properties/Paper baseline (never raised above baseline)
            step-down: 1
            step-up: 1
          view-distance:
            enabled: false                     # Explicit opt-in; never reduced silently
            min: 6
            max: -1                            # -1 = auto-detect each world's server.properties/Paper baseline (never raised above baseline)

        diagnostics:
          enabled: true                        # Enables /sorapaper diagnostics & global 100-tick p50/p95/p99 ring buffer (reloadable)
          cache-counters: true                 # Track PathTypeCache/ItemLore/MapColorCache hit/miss counters (restart required; zero overhead when false)
        """;
}
