package dev.flashseat.common.outbox;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/**
 * Keeps ONE trace per booking, even though every Kafka hop goes through the outbox.
 *
 * <p><b>The problem:</b> trace context normally travels with the call. HTTP
 * headers carry it to the next service; Kafka record headers carry it to the
 * consumer. But our events don't go straight to Kafka. They're written as a
 * ROW (in the business transaction) and sent LATER by the relay, on its own
 * scheduler thread, where nothing is being traced. Without help, every hop
 * would start a brand-new trace, and a booking would be scattered over
 * a dozen unrelated traces in Jaeger.
 *
 * <p><b>The fix:</b> the trace context becomes part of the row.
 * <ol>
 *   <li>{@link OutboxWriter} stores the current context in the
 *       {@code trace_parent} column, as a W3C {@code traceparent} string
 *       ({@code 00-<trace id>-<span id>-01}), the same text an HTTP header would carry.</li>
 *   <li>{@link OutboxRelay} reads it back and sends the record inside a span
 *       that continues that trace. Spring Kafka's own observation then adds a
 *       producer span under it and puts {@code traceparent} in the Kafka headers.</li>
 *   <li>The consumer's listener observation reads those headers: same trace.</li>
 * </ol>
 *
 * <p>When tracing is off (tests, or a service without the tracer), the NOOP
 * tracer makes all of this do nothing.
 */
public class OutboxTracing {

    static final String TRACEPARENT = "traceparent";

    private final Tracer tracer;
    private final Propagator propagator;

    public OutboxTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    public static OutboxTracing disabled() {
        return new OutboxTracing(Tracer.NOOP, Propagator.NOOP);
    }

    /** The current span as a W3C traceparent, or null when nothing is being traced. */
    String currentTraceParent() {
        TraceContext context = tracer.currentTraceContext().context();
        if (context == null) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(context, carrier, Map::put);
        return carrier.get(TRACEPARENT);
    }

    /**
     * Runs {@code send} inside an "outbox publish" span that continues the stored
     * trace. The span ends when Kafka acknowledges (or rejects) the record, so its
     * length is the real publish time. The {@code outbox.delay.ms} tag says how long
     * the row waited in the table before the relay picked it up.
     */
    <T> CompletableFuture<T> send(String traceParent, String topic, Duration waited,
                                  Supplier<CompletableFuture<T>> send) {
        if (traceParent == null) {
            return send.get(); // written outside any trace (e.g. by a scheduled sweeper)
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, traceParent), Map::get)
                .name("outbox publish")
                .tag("messaging.destination.name", topic)
                .tag("outbox.delay.ms", String.valueOf(waited.toMillis()))
                .start();
        CompletableFuture<T> result;
        try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
            result = send.get(); // KafkaTemplate's producer span becomes a child of ours
        } catch (RuntimeException e) {
            span.error(e).end();
            throw e;
        }
        return result.whenComplete((ok, error) -> {
            if (error != null) {
                span.error(error);
            }
            span.end();
        });
    }
}
