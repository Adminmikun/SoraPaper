package dev.soramc.sorapaper.command;

import ca.spottedleaf.common.time.TickData;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.soramc.sorapaper.config.SoraConfigBootstrap;
import dev.soramc.sorapaper.config.SoraRuntimeConfig;
import dev.soramc.sorapaper.config.SoraStaticConfig;
import dev.soramc.sorapaper.perf.SoraAdaptiveScaler;
import dev.soramc.sorapaper.perf.SoraDiagnostics;
import dev.soramc.sorapaper.simd.SIMDDetection;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.command.CommandSender;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.format.NamedTextColor.AQUA;
import static net.kyori.adventure.text.format.NamedTextColor.GOLD;
import static net.kyori.adventure.text.format.NamedTextColor.GRAY;
import static net.kyori.adventure.text.format.NamedTextColor.GREEN;
import static net.kyori.adventure.text.format.NamedTextColor.RED;
import static net.kyori.adventure.text.format.NamedTextColor.WHITE;
import static net.kyori.adventure.text.format.NamedTextColor.YELLOW;

/**
 * Administrative Brigadier command {@code /sorapaper status|scaler|diagnostics|mspt|reload}
 * using Adventure components.
 */
@NullMarked
public final class SoraPaperCommand {
    public static final String DESCRIPTION = "Inspect diagnostics, scaler state, MSPT, and reload SoraPaper runtime settings";
    public static final String PERMISSION_BASE = "sorapaper.command.admin";
    private static final String PERMISSION_STATUS = "sorapaper.command.status";
    private static final String PERMISSION_SCALER = "sorapaper.command.scaler";
    private static final String PERMISSION_DIAGNOSTICS = "sorapaper.command.diagnostics";
    private static final String PERMISSION_RELOAD = "sorapaper.command.reload";
    private static final String PERMISSION_MSPT = "sorapaper.command.mspt";

    private static final Component SLASH = text("/", GRAY);

    /**
     * Decoupled snapshot view for Adaptive Scaler V2 status and state-machine telemetry.
     */
    public record AdaptiveScalerView(
        SoraAdaptiveScaler.ScalerState state,
        boolean observeOnly,
        double meanMspt,
        double p50Mspt,
        double p95Mspt,
        double p99Mspt,
        double trackingMultiplier,
        int simulationDistance,
        int baselineSimDistance,
        int viewDistance,
        int baselineViewDistance,
        long degradeCount,
        long recoverCount,
        long revertCount,
        String lastAdjustmentReason,
        long lastAdjustmentTimeNs
    ) {
    }

    /**
     * Decoupled per-world synchronized TickReportData snapshot view.
     */
    public record WorldTickDataView(
        TickData.@Nullable TickReportData report5s,
        TickData.@Nullable TickReportData report10s,
        TickData.@Nullable TickReportData report1m
    ) {
    }

    /**
     * Decoupled live diagnostics snapshot for {@code /sorapaper diagnostics}.
     */
    public record DiagnosticsView(
        SoraDiagnostics.MsptStats globalMspt,
        Map<String, SoraDiagnostics.MsptStats> worldMspt,
        SoraDiagnostics.WorkerStats workers,
        SoraDiagnostics.CacheStats caches,
        SoraDiagnostics.JvmStats jvm
    ) {
    }

    @FunctionalInterface
    public interface WorldTickDataProvider {
        @Nullable WorldTickDataView generate(ServerLevel level, long now, long nsPerTick);
    }

    private static volatile Supplier<Map<String, AdaptiveScalerView>> adaptiveScalerProvider = Map::of;
    private static volatile WorldTickDataProvider worldTickDataProvider = (level, now, nsPerTick) -> null;
    private static volatile @Nullable Function<MinecraftServer, DiagnosticsView> diagnosticsProvider;

    private SoraPaperCommand() {
    }

    public static void setAdaptiveScalerProvider(final Supplier<Map<String, AdaptiveScalerView>> provider) {
        adaptiveScalerProvider = provider != null ? provider : Map::of;
    }

    public static void setWorldTickDataProvider(final @Nullable WorldTickDataProvider provider) {
        worldTickDataProvider = provider != null ? provider : (level, now, nsPerTick) -> null;
    }

    public static void setDiagnosticsProvider(final @Nullable Function<MinecraftServer, DiagnosticsView> provider) {
        diagnosticsProvider = provider;
    }

    private static boolean hasAnySubPermission(final CommandSender sender) {
        return sender.hasPermission(PERMISSION_BASE)
            || sender.hasPermission(PERMISSION_STATUS)
            || sender.hasPermission(PERMISSION_SCALER)
            || sender.hasPermission(PERMISSION_DIAGNOSTICS)
            || sender.hasPermission(PERMISSION_RELOAD)
            || sender.hasPermission(PERMISSION_MSPT);
    }

    private static String safeConfigFileName() {
        final java.nio.file.Path fileName = SoraConfigBootstrap.getConfigPath().getFileName();
        return fileName != null ? fileName.toString() : "sorapaper.yml";
    }

    public static LiteralCommandNode<CommandSourceStack> create() {
        final SoraPaperCommand cmd = new SoraPaperCommand();
        return Commands.literal("sorapaper")
            .requires(src -> hasAnySubPermission(src.getSender()))
            .executes(ctx -> {
                CommandSender sender = ctx.getSource().getSender();
                if (!sender.hasPermission(PERMISSION_BASE) && !sender.hasPermission(PERMISSION_STATUS)) {
                    sender.sendMessage(text("[SoraPaper] ", AQUA).append(text("Missing permission: " + PERMISSION_STATUS, RED)));
                    return 0;
                }
                return cmd.executeStatus(ctx);
            })
            .then(Commands.literal("status")
                .requires(src -> src.getSender().hasPermission(PERMISSION_BASE) || src.getSender().hasPermission(PERMISSION_STATUS))
                .executes(cmd::executeStatus))
            .then(Commands.literal("scaler")
                .requires(src -> src.getSender().hasPermission(PERMISSION_BASE) || src.getSender().hasPermission(PERMISSION_SCALER))
                .executes(cmd::executeScaler))
            .then(Commands.literal("diagnostics")
                .requires(src -> src.getSender().hasPermission(PERMISSION_BASE) || src.getSender().hasPermission(PERMISSION_DIAGNOSTICS))
                .executes(cmd::executeDiagnostics))
            .then(Commands.literal("reload")
                .requires(src -> src.getSender().hasPermission(PERMISSION_BASE) || src.getSender().hasPermission(PERMISSION_RELOAD))
                .executes(cmd::executeReload))
            .then(Commands.literal("mspt")
                .requires(src -> src.getSender().hasPermission(PERMISSION_BASE) || src.getSender().hasPermission(PERMISSION_MSPT))
                .executes(cmd::executeMspt))
            .build();
    }

    private int executeReload(final CommandContext<CommandSourceStack> context) {
        CommandSender sender = context.getSource().getSender();
        final String configName = safeConfigFileName();
        boolean reloaded = SoraConfigBootstrap.reload();
        if (!reloaded) {
            sender.sendMessage(text("[SoraPaper] ", AQUA)
                .append(text("Reload FAILED (invalid YAML or I/O error in ", RED))
                .append(text(configName, WHITE))
                .append(text("). Previous live configuration was preserved; check server console log.", RED)));
            return 0;
        }
        SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();

        sender.sendMessage(text("[SoraPaper] ", AQUA)
            .append(text("Reloaded runtime configuration from ", GREEN))
            .append(text(configName, WHITE)));
        sender.sendMessage(text("  Mode: ", GRAY)
            .append(text(rt.deploymentMode().name().toLowerCase(Locale.ROOT), YELLOW))
            .append(text(" | DAB max-freq: ", GRAY)).append(text(rt.dabMaxTickFreq(), WHITE))
            .append(text(" | Scaler: ", GRAY)).append(scalerModeComp(rt))
            .append(text(" | Diagnostics: ", GRAY)).append(boolComp(rt.diagnosticsEnabled())));
        sender.sendMessage(text("  Note: static-final hot-path flags, cache-counters, and thread-pool sizes require a full restart.", GRAY));
        return Command.SINGLE_SUCCESS;
    }

    private static boolean isIoUringAvailableSafe() {
        try {
            return io.netty.channel.uring.IoUring.isAvailable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int executeStatus(final CommandContext<CommandSourceStack> context) {
        CommandSender sender = context.getSource().getSender();
        MinecraftServer server = MinecraftServer.getServer();
        SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();

        sender.sendMessage(text("===== SoraPaper 26.2 Status =====", AQUA));

        // Deployment mode & compression alignment
        int compThreshold = server.getCompressionThreshold();
        Component compStatus = (rt.isProxyMode() && compThreshold >= 0)
            ? text("WARNING: compression=" + compThreshold + " (set -1 behind proxy!)", RED)
            : text("compression=" + compThreshold, GREEN);
        sender.sendMessage(text("Deployment: ", GOLD)
            .append(text(rt.deploymentMode().name().toLowerCase(Locale.ROOT), YELLOW))
            .append(text(" | ", GRAY))
            .append(compStatus)
            .append(text(" | Bedrock prefix: ", GRAY))
            .append(text(rt.bedrockUuidPrefix(), WHITE)));

        // Global MSPT p50/p95/p99 quick line
        final SoraDiagnostics.MsptStats globalMspt = SoraDiagnostics.snapshotGlobalMspt();
        if (globalMspt.sampleCount() > 0) {
            sender.sendMessage(text("Global MSPT (100t): ", GOLD)
                .append(text("mean=", GRAY)).append(colorMspt(globalMspt.meanMs()))
                .append(text("ms p50=", GRAY)).append(colorMspt(globalMspt.p50Ms()))
                .append(text("ms p95=", GRAY)).append(colorMspt(globalMspt.p95Ms()))
                .append(text("ms p99=", GRAY)).append(colorMspt(globalMspt.p99Ms()))
                .append(text("ms", GRAY)));
        }

        // Thread budgets
        sender.sendMessage(text("Threads: ", GOLD)
            .append(text("moonrise(io=" + rt.moonriseIoThreads() + ", worker=" + rt.moonriseWorkerThreads() + ")", WHITE))
            .append(text(" | netty=" + rt.nettyIoThreads(), WHITE))
            .append(text(" | spawn=" + rt.asyncMobSpawningThreads(), WHITE))
            .append(text(" | path=" + (SoraStaticConfig.ASYNC_PATHFINDING ? rt.asyncPathfindingThreads() : "off"), WHITE))
            .append(text(" | tracker=" + (SoraStaticConfig.ASYNC_ENTITY_TRACKER ? rt.asyncEntityTrackerThreads() : "off"), WHITE))
            .append(text(" | pwt=" + (SoraStaticConfig.PARALLEL_WORLD_TICKING ? rt.parallelWorldTickingThreads() : "off"), WHITE)));

        // Active static-final flags
        sender.sendMessage(text("Layer 1/2 Flags: ", GOLD)
            .append(text("SleepingBE=", GRAY)).append(boolComp(SoraStaticConfig.LITHIUM_SLEEPING_BLOCK_ENTITIES))
            .append(text(" C2ME-DFC=", GRAY)).append(boolComp(SoraStaticConfig.C2ME_DENSITY_COMPILER))
            .append(text(" PathCache=", GRAY)).append(text(SoraStaticConfig.PATH_TYPE_CACHE_SIZE, WHITE))
            .append(text(" DAB=", GRAY)).append(boolComp(SoraStaticConfig.DAB_ENABLED))
            .append(text(" AsyncSpawn=", GRAY)).append(boolComp(SoraStaticConfig.ASYNC_MOB_SPAWNING))
            .append(text(" OptSpawnChunks=", GRAY)).append(boolComp(SoraStaticConfig.OPTIMIZE_MOB_SPAWNING_CHUNKS))
            .append(text(" AsyncPath=", GRAY)).append(boolComp(SoraStaticConfig.ASYNC_PATHFINDING)));

        // Pure non-logging io_uring effectiveness check (matches EventLoopGroupHolder/NetworkTransportGuard)
        boolean ioUringEffective = SoraStaticConfig.NETWORK_IO_URING
            && server.useNativeTransport()
            && compThreshold == -1
            && isIoUringAvailableSafe();
        sender.sendMessage(text("Layer 3/4/FPS Flags: ", GOLD)
            .append(text("PriorityFlush=", GRAY)).append(boolComp(SoraStaticConfig.NETWORK_PRIORITY_FLUSH))
            .append(text(" LazyExec=", GRAY)).append(boolComp(SoraStaticConfig.NETWORK_LAZY_EXECUTE_NON_FLUSH))
            .append(text(" io_uring=", GRAY)).append(SoraStaticConfig.NETWORK_IO_URING && !ioUringEffective ? text("FALLBACK(epoll)", YELLOW) : boolComp(ioUringEffective))
            .append(text(" SafePkt=", GRAY)).append(boolComp(SoraStaticConfig.SAFE_REDUCE_USELESS_PACKETS))
            .append(text(" AsyncTracker=", GRAY)).append(boolComp(SoraStaticConfig.ASYNC_ENTITY_TRACKER))
            .append(text(" PWT=", GRAY)).append(boolComp(SoraStaticConfig.PARALLEL_WORLD_TICKING)));

        sender.sendMessage(text("SIMD: ", GOLD).append(text(SIMDDetection.statusSummary(), WHITE)));

        // Adaptive Scaler summary
        Map<String, AdaptiveScalerView> scalerMap = adaptiveScalerProvider.get();
        if (!rt.adaptiveScalerEnabled()) {
            sender.sendMessage(text("Adaptive Scaler: ", GOLD).append(text("disabled", GRAY)));
        } else if (scalerMap.isEmpty()) {
            sender.sendMessage(text("Adaptive Scaler: ", GOLD)
                .append(scalerModeComp(rt))
                .append(text(" (awaiting initial sample window)", YELLOW)));
        } else {
            sender.sendMessage(text("Adaptive Scaler: ", GOLD).append(scalerModeComp(rt)));
            for (Map.Entry<String, AdaptiveScalerView> entry : scalerMap.entrySet()) {
                AdaptiveScalerView view = entry.getValue();
                sender.sendMessage(text("  - " + entry.getKey() + " [", YELLOW)
                    .append(stateComp(view.state()))
                    .append(text("]: ", YELLOW))
                    .append(text("p50=", GRAY)).append(colorMspt(view.p50Mspt()))
                    .append(text(" p95=", GRAY)).append(colorMspt(view.p95Mspt()))
                    .append(text(" p99=", GRAY)).append(colorMspt(view.p99Mspt()))
                    .append(text("ms | track=", GRAY)).append(text(String.format(Locale.ROOT, "%.2fx", view.trackingMultiplier()), WHITE))
                    .append(text(" sim=", GRAY)).append(text(view.simulationDistance() + "/" + view.baselineSimDistance(), WHITE))
                    .append(text(" view=", GRAY)).append(text(view.viewDistance() + "/" + view.baselineViewDistance(), WHITE)));
            }
        }
        sender.sendMessage(text("Tip: ", GRAY).append(text("/sorapaper scaler | /sorapaper diagnostics | /sorapaper mspt", AQUA)));
        return Command.SINGLE_SUCCESS;
    }

    private int executeScaler(final CommandContext<CommandSourceStack> context) {
        final CommandSender sender = context.getSource().getSender();
        final SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();
        final long nowNs = System.nanoTime();

        sender.sendMessage(text("===== SoraPaper Adaptive Scaler =====", AQUA));
        sender.sendMessage(text("Mode: ", GOLD).append(scalerModeComp(rt))
            .append(text(" | Per-world: ", GRAY)).append(boolComp(rt.adaptiveScalerUsePerWorldMspt()))
            .append(text(" | Interval: ", GRAY)).append(text(rt.adaptiveScalerCheckIntervalTicks() + "t", WHITE)));
        sender.sendMessage(text("Thresholds: ", GOLD)
            .append(text("degrade(mean>" + fmt1(rt.adaptiveScalerDegradeMspt())
                + ", p95>" + fmt1(rt.adaptiveScalerDegradeP95Mspt())
                + ", p99>" + fmt1(rt.adaptiveScalerDegradeP99Mspt()) + "ms)", RED))
            .append(text(" | ", GRAY))
            .append(text("recover(mean<" + fmt1(rt.adaptiveScalerRecoverMspt())
                + ", p95<" + fmt1(rt.adaptiveScalerRecoverP95Mspt())
                + ", p99<" + fmt1(rt.adaptiveScalerRecoverP99Mspt()) + "ms)", GREEN)));
        sender.sendMessage(text("Stages: ", GOLD)
            .append(text("Tracking=", GRAY)).append(boolComp(rt.adaptiveTrackingScaleEnabled()))
            .append(text(" SimDist=", GRAY)).append(boolComp(rt.adaptiveSimDistEnabled()))
            .append(text(" ViewDist=", GRAY)).append(boolComp(rt.adaptiveViewDistEnabled()))
            .append(text(" | Cooldowns: ", GRAY))
            .append(text("down=" + rt.adaptiveScalerDegradeCooldownSeconds() + "s up=" + rt.adaptiveScalerRecoverCooldownSeconds() + "s", WHITE)));

        final Map<String, AdaptiveScalerView> scalerMap = adaptiveScalerProvider.get();
        if (!rt.adaptiveScalerEnabled()) {
            sender.sendMessage(text("  Adaptive scaler is disabled in sorapaper.yml.", GRAY));
            return Command.SINGLE_SUCCESS;
        }
        if (scalerMap.isEmpty()) {
            sender.sendMessage(text("  Awaiting initial 100-tick sample window...", YELLOW));
            return Command.SINGLE_SUCCESS;
        }
        for (final Map.Entry<String, AdaptiveScalerView> entry : scalerMap.entrySet()) {
            final AdaptiveScalerView v = entry.getValue();
            sender.sendMessage(text("  World ", GRAY).append(text(entry.getKey(), YELLOW))
                .append(text(" [", GRAY)).append(stateComp(v.state())).append(text("]", GRAY))
                .append(text(" mean=", GRAY)).append(colorMspt(v.meanMspt()))
                .append(text(" p50=", GRAY)).append(colorMspt(v.p50Mspt()))
                .append(text(" p95=", GRAY)).append(colorMspt(v.p95Mspt()))
                .append(text(" p99=", GRAY)).append(colorMspt(v.p99Mspt()))
                .append(text("ms", GRAY)));
            sender.sendMessage(text("    Applied: ", GRAY)
                .append(text("track=" + String.format(Locale.ROOT, "%.2fx", v.trackingMultiplier()), WHITE))
                .append(text(" sim=" + v.simulationDistance() + "/" + v.baselineSimDistance(), WHITE))
                .append(text(" view=" + v.viewDistance() + "/" + v.baselineViewDistance(), WHITE))
                .append(text(" | transitions(down=" + v.degradeCount() + ", up=" + v.recoverCount() + ", revert=" + v.revertCount() + ")", GRAY)));
            sender.sendMessage(text("    Last reason (" + SoraDiagnostics.formatAgeSeconds(v.lastAdjustmentTimeNs(), nowNs) + "): ", GRAY)
                .append(text(v.lastAdjustmentReason(), WHITE)));
        }
        return Command.SINGLE_SUCCESS;
    }

    private int executeDiagnostics(final CommandContext<CommandSourceStack> context) {
        final CommandSender sender = context.getSource().getSender();
        final SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();
        if (!rt.diagnosticsEnabled()) {
            sender.sendMessage(text("[SoraPaper] ", AQUA)
                .append(text("Diagnostics are disabled (set diagnostics.enabled: true in sorapaper.yml and run /sorapaper reload).", YELLOW)));
            return Command.SINGLE_SUCCESS;
        }
        final Function<MinecraftServer, DiagnosticsView> provider = diagnosticsProvider;
        if (provider == null) {
            sender.sendMessage(text("[SoraPaper] ", AQUA).append(text("Diagnostics provider not initialized yet.", RED)));
            return 0;
        }
        final DiagnosticsView diag = provider.apply(MinecraftServer.getServer());
        final long nowNs = System.nanoTime();

        sender.sendMessage(text("===== SoraPaper Diagnostics =====", AQUA));

        // 1. MSPT p50/p95/p99 (Global + Per-World)
        final SoraDiagnostics.MsptStats gm = diag.globalMspt();
        sender.sendMessage(text("MSPT (100t window):", GOLD));
        sender.sendMessage(text("  Global (" + gm.sampleCount() + "t): ", YELLOW)
            .append(text("mean=", GRAY)).append(colorMspt(gm.meanMs()))
            .append(text(" p50=", GRAY)).append(colorMspt(gm.p50Ms()))
            .append(text(" p95=", GRAY)).append(colorMspt(gm.p95Ms()))
            .append(text(" p99=", GRAY)).append(colorMspt(gm.p99Ms()))
            .append(text(" max=", GRAY)).append(colorMspt(gm.maxMs()))
            .append(text("ms", GRAY)));
        for (final Map.Entry<String, SoraDiagnostics.MsptStats> entry : diag.worldMspt().entrySet()) {
            final SoraDiagnostics.MsptStats wm = entry.getValue();
            sender.sendMessage(text("  " + entry.getKey() + " (" + wm.sampleCount() + "t): ", WHITE)
                .append(text("mean=", GRAY)).append(colorMspt(wm.meanMs()))
                .append(text(" p50=", GRAY)).append(colorMspt(wm.p50Ms()))
                .append(text(" p95=", GRAY)).append(colorMspt(wm.p95Ms()))
                .append(text(" p99=", GRAY)).append(colorMspt(wm.p99Ms()))
                .append(text("ms", GRAY)));
        }

        // 2. Worker Queue Depth & Timeouts
        final SoraDiagnostics.WorkerStats w = diag.workers();
        final SoraDiagnostics.TimeoutStats t = w.timeouts();
        sender.sendMessage(text("Workers & Queues:", GOLD));
        sender.sendMessage(text("  AsyncMobSpawn: ", YELLOW).append(boolComp(w.asyncMobSpawnEnabled()))
            .append(text(" | queue=" + w.mobSpawnQueueDepth()
                + " submitted=" + w.mobSpawnSubmitted()
                + " errors=" + w.mobSpawnErrors(), WHITE)));
        sender.sendMessage(text("  AsyncPathfinding: ", YELLOW).append(boolComp(w.asyncPathEnabled()))
            .append(text(" | queue=" + w.pathQueueDepth() + "/" + w.pathQueueCapacity()
                + " active=" + w.pathActiveThreads()
                + " done=" + w.pathCompleted()
                + " callerRuns=" + w.pathCallerRunsFallbacks(), WHITE)));
        sender.sendMessage(text("  AsyncTracker: ", YELLOW).append(boolComp(w.asyncTrackerEnabled()))
            .append(text(" | queue=" + w.trackerQueueDepth() + "/" + w.trackerQueueCapacity()
                + " inlineFallback=" + w.trackerInlineFallbacks()
                + " overlapSkips=" + w.trackerOverlapSkips()
                + " timeouts=" + t.trackerTimeouts(), WHITE)));
        sender.sendMessage(text("  ParallelWorldTicking: ", YELLOW).append(boolComp(w.pwtEnabled()))
            .append(text(" | maxThreads=" + w.pwtMaxThreads()
                + " timeouts=" + t.pwtTimeouts()
                + " otherTimeouts=" + t.otherTimeouts(), WHITE)));
        if (t.totalTimeouts() > 0L && t.lastTimeoutLabel() != null) {
            sender.sendMessage(text("  Last Timeout: ", RED)
                .append(text(t.lastTimeoutLabel() + " (" + t.lastTimeoutElapsedMs() + "ms, "
                    + SoraDiagnostics.formatAgeSeconds(t.lastTimeoutTimeNs(), nowNs) + ")", WHITE)));
        }

        // 3. Cache Hit/Miss Ratios
        final SoraDiagnostics.CacheStats c = diag.caches();
        sender.sendMessage(text("Caches & Fast Paths:", GOLD)
            .append(text(" (counters=", GRAY)).append(boolComp(c.countersEnabled())).append(text(")", GRAY)));
        sender.sendMessage(text("  PathTypeCache (" + SoraStaticConfig.PATH_TYPE_CACHE_SIZE + "): ", YELLOW)
            .append(text(String.format(Locale.ROOT, "%.1f%% hit", c.pathTypeHitRatePercent()), WHITE))
            .append(text(" (hits=" + c.pathTypeHits() + ", misses=" + c.pathTypeMisses() + ")", GRAY)));
        sender.sendMessage(text("  ItemLoreFastEquals: ", YELLOW)
            .append(text(String.format(Locale.ROOT, "%.1f%% fast", c.itemLoreFastRatePercent()), WHITE))
            .append(text(" (fast=" + c.itemLoreFastHits() + ", fallback=" + c.itemLoreFallbacks() + ")", GRAY)));
        sender.sendMessage(text("  MapColorCache (SoraDraw): ", YELLOW)
            .append(text(c.mapColorCacheReady() ? "READY" : "BUILDING/IDLE", c.mapColorCacheReady() ? GREEN : YELLOW))
            .append(text(" | cachedPx=" + c.mapColorCacheHits()
                + " simdPx=" + c.mapColorSimdPixels()
                + " scalarPx=" + c.mapColorScalarPixels(), GRAY)));
        sender.sendMessage(text("  Lithium Active Trackers: ", YELLOW)
            .append(text("itemSections=" + c.lithiumItemTrackerSections()
                + ", containerSections=" + c.lithiumContainerTrackerSections(), WHITE)));

        // 4. Adaptive Scaler Last Adjustment Reason
        final Map<String, AdaptiveScalerView> scalerMap = adaptiveScalerProvider.get();
        sender.sendMessage(text("Adaptive Scaler (", GOLD).append(scalerModeComp(rt)).append(text("):", GOLD)));
        if (scalerMap.isEmpty()) {
            sender.sendMessage(text("  awaiting initial sample window", GRAY));
        } else {
            for (final Map.Entry<String, AdaptiveScalerView> entry : scalerMap.entrySet()) {
                final AdaptiveScalerView v = entry.getValue();
                sender.sendMessage(text("  " + entry.getKey() + " [", YELLOW)
                    .append(stateComp(v.state()))
                    .append(text("]: ", YELLOW))
                    .append(text(v.lastAdjustmentReason(), WHITE))
                    .append(text(" (" + SoraDiagnostics.formatAgeSeconds(v.lastAdjustmentTimeNs(), nowNs) + ")", GRAY)));
            }
        }

        // 5. JVM & SIMD
        final SoraDiagnostics.JvmStats jvm = diag.jvm();
        sender.sendMessage(text("JVM & SIMD: ", GOLD)
            .append(text("heap=" + jvm.heapUsedMb() + "/" + jvm.heapCommittedMb() + "/" + jvm.heapMaxMb() + "MB", WHITE))
            .append(text(" | gc=" + jvm.gcCount() + " (" + jvm.gcTimeMs() + "ms)", GRAY))
            .append(text(" | threads=" + jvm.liveThreads(), GRAY))
            .append(text(" | SIMD=" + SIMDDetection.statusSummary(), WHITE)));
        return Command.SINGLE_SUCCESS;
    }

    private int executeMspt(final CommandContext<CommandSourceStack> context) {
        CommandSender sender = context.getSource().getSender();
        MinecraftServer server = MinecraftServer.getServer();
        long now = System.nanoTime();
        long nsPerTick = server.tickRateManager().nanosecondsPerTick();

        sender.sendMessage(text("SoraPaper MSPT ", AQUA)
            .append(text("(avg/min/max) from last 5s, 10s, 1m:", GRAY)));
        sender.sendMessage(formatTickRow("Global", server.tickTimes5s, server.tickTimes10s, server.tickTimes1m, now, nsPerTick));

        boolean anyWorldData = false;
        for (ServerLevel level : server.getAllLevels()) {
            WorldTickDataView view = worldTickDataProvider.generate(level, now, nsPerTick);
            if (view != null) {
                anyWorldData = true;
                String name = level.dimension().identifier().toString();
                sender.sendMessage(formatTickReports(
                    name,
                    view.report5s(),
                    view.report10s(),
                    view.report1m()
                ));
            }
        }
        if (!anyWorldData) {
            sender.sendMessage(text("  (Per-world MSPT counters activate once per-world TickData tracking is enabled)", GRAY));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static Component formatTickRow(
        final String label,
        final TickData t5s,
        final TickData t10s,
        final TickData t1m,
        final long now,
        final long nsPerTick
    ) {
        return formatTickReports(
            label,
            t5s.generateTickReport(null, now, nsPerTick),
            t10s.generateTickReport(null, now, nsPerTick),
            t1m.generateTickReport(null, now, nsPerTick)
        );
    }

    private static Component formatTickReports(
        final String label,
        final TickData.@Nullable TickReportData r5s,
        final TickData.@Nullable TickReportData r10s,
        final TickData.@Nullable TickReportData r1m
    ) {
        List<Component> c5 = evalReport(r5s);
        List<Component> c10 = evalReport(r10s);
        List<Component> c60 = evalReport(r1m);

        return text("  ◴ ", GOLD)
            .append(text(label + ": ", YELLOW))
            .append(c5.get(0)).append(SLASH).append(c5.get(1)).append(SLASH).append(c5.get(2))
            .append(text(", ", GRAY))
            .append(c10.get(0)).append(SLASH).append(c10.get(1)).append(SLASH).append(c10.get(2))
            .append(text(", ", GRAY))
            .append(c60.get(0)).append(SLASH).append(c60.get(1)).append(SLASH).append(c60.get(2));
    }

    private static List<Component> evalReport(final TickData.@Nullable TickReportData report) {
        double avg = report == null ? 0.0 : report.timePerTickData().segmentAll().average() * 1.0E-6D;
        double min = report == null ? 0.0 : report.timePerTickData().segmentAll().least() * 1.0E-6D;
        double max = report == null ? 0.0 : report.timePerTickData().segmentAll().greatest() * 1.0E-6D;
        return List.of(colorMspt(avg), colorMspt(min), colorMspt(max));
    }

    private static Component colorMspt(final double ms) {
        NamedTextColor color = ms < 25.0 ? GREEN : (ms < 40.0 ? YELLOW : RED);
        return text(fmt1(ms), color);
    }

    private static String fmt1(final double val) {
        return String.format(Locale.ROOT, "%.1f", val);
    }

    private static Component stateComp(final SoraAdaptiveScaler.ScalerState state) {
        return switch (state) {
            case NORMAL -> text("NORMAL", GREEN);
            case DEGRADED -> text("DEGRADED", RED);
            case RECOVERING -> text("RECOVERING", YELLOW);
        };
    }

    private static Component scalerModeComp(final SoraRuntimeConfig.Snapshot rt) {
        if (!rt.adaptiveScalerEnabled()) {
            return text("OFF", GRAY);
        }
        return rt.adaptiveScalerObserveOnly()
            ? text("OBSERVE-ONLY", YELLOW)
            : text("ACTIVE", GREEN);
    }

    private static Component boolComp(final boolean value) {
        return text(value ? "ON" : "OFF", value ? GREEN : GRAY);
    }
}
