package dev.soramc.sorapaper.command;

import ca.spottedleaf.common.time.TickData;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.LiteralCommandNode;
import dev.soramc.sorapaper.config.SoraConfigBootstrap;
import dev.soramc.sorapaper.config.SoraRuntimeConfig;
import dev.soramc.sorapaper.config.SoraStaticConfig;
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
import java.util.Map;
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
 * Administrative Brigadier command {@code /sorapaper reload|status|mspt} using Adventure components.
 */
@NullMarked
public final class SoraPaperCommand {
    public static final String DESCRIPTION = "Inspect and reload SoraPaper runtime performance settings";
    public static final String PERMISSION_BASE = "sorapaper.command.admin";
    private static final String PERMISSION_STATUS = "sorapaper.command.status";
    private static final String PERMISSION_RELOAD = "sorapaper.command.reload";
    private static final String PERMISSION_MSPT = "sorapaper.command.mspt";

    private static final Component SLASH = text("/", GRAY);

    /**
     * Decoupled snapshot view for Adaptive Scaler status (registered by SoraAdaptiveScaler in Wave 2).
     */
    public record AdaptiveScalerView(
        double meanMspt,
        double p95Mspt,
        double trackingMultiplier,
        int simulationDistance,
        int viewDistance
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

    @FunctionalInterface
    public interface WorldTickDataProvider {
        @Nullable WorldTickDataView generate(ServerLevel level, long now, long nsPerTick);
    }

    private static volatile Supplier<Map<String, AdaptiveScalerView>> adaptiveScalerProvider = Map::of;
    private static volatile WorldTickDataProvider worldTickDataProvider = (level, now, nsPerTick) -> null;

    private SoraPaperCommand() {
    }

    public static void setAdaptiveScalerProvider(final Supplier<Map<String, AdaptiveScalerView>> provider) {
        adaptiveScalerProvider = provider != null ? provider : Map::of;
    }

    public static void setWorldTickDataProvider(final @Nullable WorldTickDataProvider provider) {
        worldTickDataProvider = provider != null ? provider : (level, now, nsPerTick) -> null;
    }

    private static boolean hasAnySubPermission(final CommandSender sender) {
        return sender.hasPermission(PERMISSION_BASE)
            || sender.hasPermission(PERMISSION_STATUS)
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
            .append(text(rt.deploymentMode().name().toLowerCase(java.util.Locale.ROOT), YELLOW))
            .append(text(" | DAB max-freq: ", GRAY)).append(text(rt.dabMaxTickFreq(), WHITE))
            .append(text(" | Adaptive Scaler: ", GRAY)).append(boolComp(rt.adaptiveScalerEnabled())));
        sender.sendMessage(text("  Note: static-final hot-path flags and thread-pool sizes require a full restart.", GRAY));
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
            .append(text(rt.deploymentMode().name().toLowerCase(java.util.Locale.ROOT), YELLOW))
            .append(text(" | ", GRAY))
            .append(compStatus)
            .append(text(" | Bedrock prefix: ", GRAY))
            .append(text(rt.bedrockUuidPrefix(), WHITE)));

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

        // Adaptive Scaler per-world state
        Map<String, AdaptiveScalerView> scalerMap = adaptiveScalerProvider.get();
        if (!rt.adaptiveScalerEnabled()) {
            sender.sendMessage(text("Adaptive Scaler: ", GOLD).append(text("disabled", GRAY)));
        } else if (scalerMap.isEmpty()) {
            sender.sendMessage(text("Adaptive Scaler: ", GOLD)
                .append(text("enabled (awaiting initial sample window)", YELLOW)));
        } else {
            sender.sendMessage(text("Adaptive Scaler (per-world):", GOLD));
            for (Map.Entry<String, AdaptiveScalerView> entry : scalerMap.entrySet()) {
                AdaptiveScalerView view = entry.getValue();
                sender.sendMessage(text("  - " + entry.getKey() + ": ", YELLOW)
                    .append(text("mean=", GRAY)).append(colorMspt(view.meanMspt()))
                    .append(text("ms p95=", GRAY)).append(colorMspt(view.p95Mspt()))
                    .append(text("ms | track=", GRAY)).append(text(String.format(java.util.Locale.ROOT, "%.2fx", view.trackingMultiplier()), WHITE))
                    .append(text(" sim=", GRAY)).append(text(view.simulationDistance(), WHITE))
                    .append(text(" view=", GRAY)).append(text(view.viewDistance(), WHITE)));
            }
        }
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
        return text(String.format(java.util.Locale.ROOT, "%.1f", ms), color);
    }

    private static Component boolComp(final boolean value) {
        return text(value ? "ON" : "OFF", value ? GREEN : GRAY);
    }
}
