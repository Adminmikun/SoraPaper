package dev.soramc.sorapaper.async;

import org.dreeam.leaf.async.tracker.AsyncTracker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncTrackerOverlapGuardTest {

    @Test
    void detectsRunningTimedOutFutureWithoutCancellingIt() throws Exception {
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final Future<String> running = exec.submit(() -> {
                started.countDown();
                release.await(5, TimeUnit.SECONDS);
                return "done";
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));

            @SuppressWarnings("unchecked")
            final Future<String>[] batch = new Future[] { running };
            final SoraBoundedTaskWaiter.BatchOutcome outcome = SoraBoundedTaskWaiter.awaitArray(
                batch,
                25L,
                "AsyncTrackerOverlapGuardTest",
                null
            );

            assertTrue(outcome.timedOut(), "Stalled worker must time out");
            assertTrue(
                AsyncTracker.hasStillRunningFutures(batch),
                "Timed-out worker must stay !isDone() so overlap protection triggers"
            );

            release.countDown();
            assertTrue(running.get(5, TimeUnit.SECONDS).equals("done"));
            assertFalse(
                AsyncTracker.hasStillRunningFutures(batch),
                "Once worker finishes, overlap guard must clear"
            );
        } finally {
            release.countDown();
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void handlesNullAndEmptyArraysSafely() {
        assertFalse(AsyncTracker.hasStillRunningFutures(null));
        assertFalse(AsyncTracker.hasStillRunningFutures(new Future<?>[0]));
        assertFalse(AsyncTracker.hasStillRunningFutures(new Future<?>[] { null }));
    }
}
