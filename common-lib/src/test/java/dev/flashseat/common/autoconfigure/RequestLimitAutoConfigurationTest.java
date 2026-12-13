package dev.flashseat.common.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class RequestLimitAutoConfigurationTest {

    @Test
    void runsAtMostTheLimitAtOnceAndQueuesTheRest() throws Exception {
        int limit = 5;
        int tasks = 50;
        ThreadPoolExecutor executor = RequestLimitAutoConfiguration.limitedVirtualThreads(limit);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger mostAtOnce = new AtomicInteger();
        AtomicInteger onVirtualThreads = new AtomicInteger();
        CountDownLatch slotsFull = new CountDownLatch(limit);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(tasks);

        for (int i = 0; i < tasks; i++) {
            executor.execute(() -> {
                mostAtOnce.accumulateAndGet(running.incrementAndGet(), Math::max);
                if (Thread.currentThread().isVirtual()) {
                    onVirtualThreads.incrementAndGet();
                }
                slotsFull.countDown();
                awaitQuietly(release);
                running.decrementAndGet();
                done.countDown();
            });
        }

        // All slots are busy; everything else waits in the queue, nothing is refused
        assertThat(slotsFull.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.getQueue()).hasSize(tasks - limit);

        release.countDown();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(mostAtOnce).hasValue(limit);
        assertThat(onVirtualThreads).hasValue(tasks);
        executor.shutdown();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
