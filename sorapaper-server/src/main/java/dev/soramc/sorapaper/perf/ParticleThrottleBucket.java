/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import dev.soramc.sorapaper.network.BedrockDetector;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Zero-allocation per-player particle rate limiter with distance-based LOD scaling and Bedrock
 * (Floodgate UUID) awareness.
 *
 * <p>Intended to be stored directly as a field on {@code ServerPlayer} and queried from
 * {@code ServerLevel#sendParticles(ServerPlayer, boolean, double, double, double, Packet)} so both
 * vanilla and Bukkit {@code World#spawnParticle} calls (bosses, cosmetics, skill plugins) are
 * governed uniformly.
 *
 * <p>Distance tiers (defaults from {@code sorapaper.yml}):
 * <ul>
 *   <li>{@code < 16.0} blocks: full fidelity (100% of requested count; deducts from tick budget for
 *       far-tier accounting without ever dropping or shrinking close-range packets).</li>
 *   <li>{@code 16.0..32.0} blocks: proportional count scaling ({@code 1.0x -> 0.25x}, always keeping
 *       {@code >= 1} while tick budget remains so boss AoE telegraphs remain visible).</li>
 *   <li>{@code > 32.0} blocks: hard per-tick budget cap ({@code max-per-tick-java: 60},
 *       {@code max-per-tick-bedrock: 30} via {@link BedrockDetector}), enforced even when
 *       {@code overrideLimiter == true}.</li>
 * </ul>
 *
 * <p>Minecraft directional/colored single-particle packets use {@code count == 0}; therefore
 * {@link #DECISION_DROP} is {@code -1}, while {@code 0} means "send directional particle unmodified".
 */
public final class ParticleThrottleBucket {

    /** Returned by {@link #evaluate} when a particle packet should be dropped. */
    public static final int DECISION_DROP = -1;

    private long lastTick = Long.MIN_VALUE;
    private int remainingBudget;

    /**
     * Immutable configuration snapshot for {@link ParticleThrottleBucket}.
     */
    public static final class Config {
        private final boolean enabled;
        private final double fullFidelityDistance;
        private final double fullFidelityDistSq;
        private final double hardCapDistance;
        private final double hardCapDistSq;
        private final int maxPerTickJava;
        private final int maxPerTickBedrock;
        private final Set<String> exemptParticles;

        public Config(
            final boolean enabled,
            final double fullFidelityDistance,
            final double hardCapDistance,
            final int maxPerTickJava,
            final int maxPerTickBedrock,
            final @Nullable Collection<String> exemptParticles
        ) {
            this.enabled = enabled;
            this.fullFidelityDistance = Math.max(0.0, fullFidelityDistance);
            this.fullFidelityDistSq = this.fullFidelityDistance * this.fullFidelityDistance;
            this.hardCapDistance = Math.max(this.fullFidelityDistance, hardCapDistance);
            this.hardCapDistSq = this.hardCapDistance * this.hardCapDistance;
            this.maxPerTickJava = Math.max(0, maxPerTickJava);
            this.maxPerTickBedrock = Math.max(0, maxPerTickBedrock);

            if (exemptParticles == null || exemptParticles.isEmpty()) {
                this.exemptParticles = Set.of();
            } else {
                final Set<String> normalized = new HashSet<>(exemptParticles.size() * 2);
                for (final String entry : exemptParticles) {
                    if (entry != null && !entry.isBlank()) {
                        final String lower = entry.trim().toLowerCase(Locale.ROOT);
                        normalized.add(lower);
                        if (lower.startsWith("minecraft:")) {
                            normalized.add(lower.substring("minecraft:".length()));
                        } else if (lower.indexOf(':') < 0) {
                            normalized.add("minecraft:" + lower);
                        }
                    }
                }
                this.exemptParticles = Collections.unmodifiableSet(normalized);
            }
        }

        public static Config defaults() {
            return new Config(
                true,
                16.0,
                32.0,
                60,
                30,
                Set.of("minecraft:dragon_breath", "minecraft:sonic_boom")
            );
        }

        public boolean enabled() {
            return this.enabled;
        }

        public double fullFidelityDistance() {
            return this.fullFidelityDistance;
        }

        public double fullFidelityDistSq() {
            return this.fullFidelityDistSq;
        }

        public double hardCapDistance() {
            return this.hardCapDistance;
        }

        public double hardCapDistSq() {
            return this.hardCapDistSq;
        }

        public int maxPerTickJava() {
            return this.maxPerTickJava;
        }

        public int maxPerTickBedrock() {
            return this.maxPerTickBedrock;
        }

        public Set<String> exemptParticles() {
            return this.exemptParticles;
        }

        public boolean isExempt(final @Nullable String particleId) {
            if (particleId == null || this.exemptParticles.isEmpty()) {
                return false;
            }
            if (this.exemptParticles.contains(particleId)) {
                return true;
            }
            return this.exemptParticles.contains(particleId.toLowerCase(Locale.ROOT));
        }
    }

    /**
     * Evaluates a particle send using {@link BedrockDetector} on the recipient player's UUID.
     *
     * @return {@link #DECISION_DROP} ({@code -1}) to drop, {@code 0} to send a directional
     *         ({@code count == 0}) particle, or {@code 1..requestedCount} for the allowed count
     */
    public int evaluate(
        final long currentTick,
        final double distanceSquared,
        final int requestedCount,
        final @Nullable String particleId,
        final @Nullable UUID recipientUuid,
        final Config config
    ) {
        return evaluate(
            currentTick,
            distanceSquared,
            requestedCount,
            particleId,
            BedrockDetector.isBedrock(recipientUuid),
            config
        );
    }

    /**
     * Core zero-allocation particle evaluation.
     *
     * @param currentTick     server tick counter
     * @param distanceSquared squared Euclidean distance from recipient to particle origin
     * @param requestedCount  packet particle count ({@code 0} represents 1 directional/RGB particle)
     * @param particleId      namespaced particle type ID (e.g. {@code "minecraft:flame"})
     * @param isBedrock       whether the recipient is a Bedrock/Geyser player
     * @param config          active particle throttle configuration
     * @return {@link #DECISION_DROP} ({@code -1}) to drop, or the allowed packet count ({@code >= 0})
     */
    public synchronized int evaluate(
        final long currentTick,
        final double distanceSquared,
        final int requestedCount,
        final @Nullable String particleId,
        final boolean isBedrock,
        final Config config
    ) {
        if (!config.enabled() || requestedCount < 0) {
            return requestedCount;
        }
        if (config.isExempt(particleId)) {
            return requestedCount;
        }

        if (currentTick != this.lastTick) {
            this.lastTick = currentTick;
            this.remainingBudget = isBedrock ? config.maxPerTickBedrock() : config.maxPerTickJava();
        }

        final int effectiveCost = Math.max(1, requestedCount);

        // Tier 1 (< 16 blocks): guaranteed full fidelity (never dropped or shrunk).
        if (distanceSquared < config.fullFidelityDistSq()) {
            this.remainingBudget = Math.max(0, this.remainingBudget - effectiveCost);
            return requestedCount;
        }

        if (this.remainingBudget <= 0) {
            return DECISION_DROP;
        }

        // Tier 2 (16..32 blocks): distance-proportional count scaling, always keeping >= 1 while
        // budget remains so boss AoE telegraphs stay visible.
        if (distanceSquared <= config.hardCapDistSq()) {
            if (requestedCount == 0) {
                this.remainingBudget--;
                return 0;
            }
            final double range = config.hardCapDistance() - config.fullFidelityDistance();
            final double factor;
            if (range <= 0.0) {
                factor = 0.25;
            } else {
                final double dist = Math.sqrt(distanceSquared);
                final double progress = Math.max(0.0, Math.min(1.0, (dist - config.fullFidelityDistance()) / range));
                factor = 1.0 - 0.75 * progress;
            }
            final int scaled = Math.max(1, (int) Math.round(requestedCount * factor));
            final int allowed = Math.min(scaled, this.remainingBudget);
            if (allowed <= 0) {
                return DECISION_DROP;
            }
            this.remainingBudget -= allowed;
            return allowed;
        }

        // Tier 3 (> 32 blocks): strict hard per-tick cap (Java vs Bedrock), even if overrideLimiter=true.
        if (requestedCount == 0) {
            this.remainingBudget--;
            return 0;
        }
        final int allowed = Math.min(requestedCount, this.remainingBudget);
        if (allowed <= 0) {
            return DECISION_DROP;
        }
        this.remainingBudget -= allowed;
        return allowed;
    }

    /**
     * Returns the remaining particle budget for the active tick (useful for telemetry/testing).
     */
    public synchronized int getRemainingBudget() {
        return this.remainingBudget;
    }

    /**
     * Resets per-tick state (e.g. on player respawn or world change).
     */
    public synchronized void reset() {
        this.lastTick = Long.MIN_VALUE;
        this.remainingBudget = 0;
    }

    /**
     * Returns either the original {@code packet} (if {@code adjustedCount == packet.getCount()}) or
     * a cloned {@link ClientboundLevelParticlesPacket} with its particle count reduced to
     * {@code adjustedCount}.
     */
    public static @Nullable ClientboundLevelParticlesPacket applyCount(
        final ClientboundLevelParticlesPacket packet,
        final int adjustedCount
    ) {
        if (adjustedCount == DECISION_DROP) {
            return null;
        }
        if (adjustedCount == packet.getCount()) {
            return packet;
        }
        return new ClientboundLevelParticlesPacket(
            packet.getParticle(),
            packet.isOverrideLimiter(),
            packet.alwaysShow(),
            packet.getX(),
            packet.getY(),
            packet.getZ(),
            packet.getXDist(),
            packet.getYDist(),
            packet.getZDist(),
            packet.getMaxSpeed(),
            adjustedCount
        );
    }
}
