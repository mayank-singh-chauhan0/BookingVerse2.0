package dev.flashseat.common.autoconfigure;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.tomcat.ConfigurableTomcatWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * A limit on how many HTTP requests one instance works on AT THE SAME TIME.
 *
 * <p><b>Why do we need one?</b> (Found by the Stage 8 load test.) Classic Tomcat
 * has 200 threads, so request 201 waits. With virtual threads every request
 * gets its own thread immediately, and that limit silently disappears. Threads
 * became cheap, but a request in progress isn't: Tomcat's buffers plus the
 * thread's stack are about 70 KB. When 5,000 users joined the waiting room within
 * 10 seconds, 2,700 requests were in progress at once, the 256 MB heap was full,
 * the garbage collector took all the CPU, and NOBODY got an answer.
 *
 * <p>Working on everything at once isn't faster either: all those requests
 * compete for the same CPUs and the same 20 database connections. So: work on
 * {@code max-concurrent-requests}, let the others wait in a queue, where they
 * cost little (their buffers and stack don't exist yet).
 *
 * <p><b>"Never pool virtual threads"?</b> That advice is about pooling them to
 * save the cost of creating them, which is pointless. Here the pool is used for
 * its other feature: a fixed number of workers with a queue in front. A
 * {@code Semaphore} inside a filter is the usual alternative, but it would be too
 * late: a request waiting there already owns its thread, stack and buffers.
 *
 * <p>Open SSE streams don't count: an async request gives its thread back as
 * soon as the controller returns.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(ConfigurableTomcatWebServerFactory.class)
@ConditionalOnProperty(name = "spring.threads.virtual.enabled", havingValue = "true")
public class RequestLimitAutoConfiguration {

    private final ThreadPoolExecutor requestExecutor;

    public RequestLimitAutoConfiguration(@Value("${flashseat.http.max-concurrent-requests:200}") int maxConcurrent) {
        this.requestExecutor = limitedVirtualThreads(maxConcurrent);
    }

    /** At most {@code maxConcurrent} tasks run at once, each on a virtual thread; the rest wait in line. */
    static ThreadPoolExecutor limitedVirtualThreads(int maxConcurrent) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(maxConcurrent, maxConcurrent, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), Thread.ofVirtual().name("http-", 0).factory());
        executor.allowCoreThreadTimeOut(true);   // a quiet service keeps no idle threads around
        return executor;
    }

    /**
     * Spring Boot's own customizer installs an UNLIMITED virtual thread executor
     * (its order is 1). A customizer without an order runs last, so ours wins.
     */
    @Bean
    WebServerFactoryCustomizer<ConfigurableTomcatWebServerFactory> limitConcurrentRequests() {
        return factory -> factory.addProtocolHandlerCustomizers(
                protocolHandler -> protocolHandler.setExecutor(requestExecutor));
    }

    /** "Is this instance saturated?" waiting > 0 for long means: more instances, or faster requests. */
    @Bean
    MeterBinder requestLimitMetrics() {
        return registry -> {
            Gauge.builder("flashseat.http.requests.active", requestExecutor, ThreadPoolExecutor::getActiveCount)
                    .description("HTTP requests being worked on right now")
                    .register(registry);
            Gauge.builder("flashseat.http.requests.waiting", requestExecutor, executor -> executor.getQueue().size())
                    .description("HTTP requests waiting for a free slot")
                    .register(registry);
        };
    }
}
