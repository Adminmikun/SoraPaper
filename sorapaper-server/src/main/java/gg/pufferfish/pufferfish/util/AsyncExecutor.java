package gg.pufferfish.pufferfish.util;

import it.unimi.dsi.fastutil.PriorityQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import net.minecraft.util.Util;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

public class AsyncExecutor implements Runnable {

    private final Logger LOGGER = LogManager.getLogger("Leaf");
    private final PriorityQueue<Runnable> jobs = new ObjectArrayFIFOQueue<>();
    public final Thread thread;
    private volatile boolean killswitch = false;
    private final AtomicLong submittedCount = new AtomicLong();
    private final AtomicLong errorCount = new AtomicLong();

    public AsyncExecutor(String threadName) {
        this.thread = Thread.ofPlatform()
            .name(threadName)
            .priority(Thread.NORM_PRIORITY - 1)
            .daemon(false)
            .uncaughtExceptionHandler(Util::onThreadException)
            .unstarted(this);
    }

    public void start() {
        thread.start();
    }

    public void join(long millis) throws InterruptedException {
        killswitch = true;
        LockSupport.unpark(thread);
        thread.join(millis);
    }

    public int getPendingTaskCount() {
        synchronized (jobs) {
            return jobs.size();
        }
    }

    public long getSubmittedCount() {
        return submittedCount.get();
    }

    public long getErrorCount() {
        return errorCount.get();
    }

    public void submit(Runnable runnable) {
        submittedCount.incrementAndGet();
        synchronized (jobs) {
            jobs.enqueue(runnable);
        }
        LockSupport.unpark(thread);
    }

    @Override
    public void run() {
        while (!killswitch) {
            try {
                Runnable runnable = null;

                synchronized (jobs) {
                    if (!jobs.isEmpty()) {
                        runnable = jobs.dequeue();
                    }
                }

                if (runnable == null) {
                    LockSupport.park();
                    continue;
                }

                runnable.run();
            } catch (Exception e) {
                errorCount.incrementAndGet();
                LOGGER.error("Failed to execute async job for thread {}", thread.getName(), e);
            }
        }
    }
}
