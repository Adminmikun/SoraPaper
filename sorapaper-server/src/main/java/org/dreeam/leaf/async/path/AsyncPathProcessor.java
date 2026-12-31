package org.dreeam.leaf.async.path;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import dev.soramc.sorapaper.config.SoraRuntimeConfig;
import dev.soramc.sorapaper.config.SoraStaticConfig;
import net.minecraft.util.Util;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Handles off-thread scheduling for Petal/Leaf Async Pathfinding, wired to SoraPaper's
 * parameterized thread pool config with bounded queue and strict {@code CALLER_RUNS} policy.
 */
@NullMarked
public final class AsyncPathProcessor {

    private static final String THREAD_PREFIX = "SoraPaper Async Pathfinding";
    public static final Logger LOGGER = LogManager.getLogger(THREAD_PREFIX);
    private static volatile long lastWarnMillis = 0L;
    private static volatile int configuredQueueCapacity = 0;
    private static final java.util.concurrent.atomic.AtomicLong REJECTED_CALLER_RUNS_COUNT = new java.util.concurrent.atomic.AtomicLong();
    public static volatile @Nullable ThreadPoolExecutor PATH_PROCESSING_EXECUTOR = null;

    public static synchronized void init() {
        if (!SoraStaticConfig.ASYNC_PATHFINDING) {
            return;
        }
        if (PATH_PROCESSING_EXECUTOR == null) {
            int threads = Math.max(1, SoraRuntimeConfig.get().asyncPathfindingThreads());
            int queueCapacity = Math.max(16, SoraRuntimeConfig.get().asyncPathfindingQueueSize());
            configuredQueueCapacity = queueCapacity;
            PATH_PROCESSING_EXECUTOR = new ThreadPoolExecutor(
                threads,
                threads,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                getThreadFactory(),
                getRejectedPolicy()
            );
            PATH_PROCESSING_EXECUTOR.allowCoreThreadTimeOut(true);
            LOGGER.info("Initialized Async Pathfinding pool (threads={}, queueSize={}, rejectPolicy=CALLER_RUNS, minAsyncDistance={})",
                threads, queueCapacity, SoraRuntimeConfig.get().asyncPathfindingMinDistance());
        }
    }

    public static int getQueueDepth() {
        final ThreadPoolExecutor executor = PATH_PROCESSING_EXECUTOR;
        return executor == null ? 0 : executor.getQueue().size();
    }

    public static int getQueueCapacity() {
        return configuredQueueCapacity > 0 ? configuredQueueCapacity : SoraRuntimeConfig.get().asyncPathfindingQueueSize();
    }

    public static int getActiveThreads() {
        final ThreadPoolExecutor executor = PATH_PROCESSING_EXECUTOR;
        return executor == null ? 0 : executor.getActiveCount();
    }

    public static long getCompletedTaskCount() {
        final ThreadPoolExecutor executor = PATH_PROCESSING_EXECUTOR;
        return executor == null ? 0L : executor.getCompletedTaskCount();
    }

    public static long getRejectedCallerRunsCount() {
        return REJECTED_CALLER_RUNS_COUNT.get();
    }

    public static synchronized void shutdown() {
        ThreadPoolExecutor executor = PATH_PROCESSING_EXECUTOR;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5L, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
            PATH_PROCESSING_EXECUTOR = null;
        }
    }

    static void queue(Runnable path) {
        ThreadPoolExecutor executor = PATH_PROCESSING_EXECUTOR;
        if (executor == null || executor.isShutdown()) {
            path.run();
            return;
        }
        executor.execute(path);
    }

    private static ThreadFactory getThreadFactory() {
        return new ThreadFactoryBuilder()
            .setNameFormat(THREAD_PREFIX + " Thread - %d")
            .setDaemon(true)
            .setPriority(Thread.NORM_PRIORITY - 2)
            .setUncaughtExceptionHandler(Util::onThreadException)
            .build();
    }

    private static RejectedExecutionHandler getRejectedPolicy() {
        return (Runnable rejectedTask, ThreadPoolExecutor executor) -> {
            // SoraPaper enforces CALLER_RUNS (FLUSH_ALL drains entire backlog onto main thread causing MSPT spikes)
            REJECTED_CALLER_RUNS_COUNT.incrementAndGet();
            if (!executor.isShutdown()) {
                rejectedTask.run();
            }
            long now = System.currentTimeMillis();
            if (now - lastWarnMillis > 30000L) {
                LOGGER.warn("Async pathfinding queue is full; running rejected task on caller thread (CALLER_RUNS). Consider raising threads.async-pathfinding or async.pathfinding.queue-size in sorapaper.yml.");
                lastWarnMillis = now;
            }
        };
    }
}
