package dev.flashseat.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;

/**
 * Uses the REAL OpenTelemetry SDK (the same one the services run), with an
 * in-memory exporter instead of Jaeger, so we can look at the finished spans.
 */
class OutboxTracingTest {

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private SdkTracerProvider provider;
    private Tracer tracer;
    private OutboxTracing tracing;

    @BeforeEach
    void setUp() {
        provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter)) // export each span as it ends
                .build();
        // "var": OpenTelemetry's Tracer has the same simple name as Micrometer's
        var otelTracer = provider.get("test");
        OtelCurrentTraceContext current = new OtelCurrentTraceContext();
        tracer = new OtelTracer(otelTracer, current, event -> { },
                new OtelBaggageManager(current, List.of(), List.of()));
        OtelPropagator propagator = new OtelPropagator(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otelTracer);
        tracing = new OutboxTracing(tracer, propagator);
    }

    @AfterEach
    void tearDown() {
        provider.close();
    }

    @Test
    void noTraceParentOutsideASpan() {
        assertThat(tracing.currentTraceParent()).isNull();
    }

    @Test
    void storedTraceParentIsContinuedByTheRelay() {
        // 1. "HTTP request" span: the writer stores its context in the row
        Span request = tracer.nextSpan().name("POST /bookings").start();
        String traceParent;
        try (Tracer.SpanInScope scope = tracer.withSpan(request)) {
            traceParent = tracing.currentTraceParent();
        } finally {
            request.end();
        }
        assertThat(traceParent)
                // version-traceId-spanId-flags. Flags bit 1 = sampled; newer SDKs
                // also set bit 2 ("trace id is random"), so 01 or 03.
                .matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[13]")
                .contains(request.context().traceId());

        // 2. Later, on another thread with no trace: the relay sends the row.
        //    The span created inside stands in for KafkaTemplate's producer span.
        tracing.send(traceParent, "booking.created", Duration.ofMillis(150), () -> {
            tracer.nextSpan().name("booking.created send").start().end();
            return CompletableFuture.completedFuture("acked");
        }).join();

        SpanData requestSpan = span("POST /bookings");
        SpanData publish = span("outbox publish");
        SpanData producer = span("booking.created send");

        // One trace: request -> outbox publish -> producer
        assertThat(publish.getTraceId()).isEqualTo(requestSpan.getTraceId());
        assertThat(publish.getParentSpanId()).isEqualTo(requestSpan.getSpanId());
        assertThat(producer.getTraceId()).isEqualTo(requestSpan.getTraceId());
        assertThat(producer.getParentSpanId()).isEqualTo(publish.getSpanId());
        assertThat(publish.getAttributes().asMap().values()).contains("booking.created", "150");
    }

    @Test
    void failedSendMarksTheSpanAsError() {
        String traceParent = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

        CompletableFuture<String> result = tracing.send(traceParent, "seats.hold", Duration.ZERO,
                () -> CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertThatThrownBy(result::join).hasCauseInstanceOf(IllegalStateException.class);
        SpanData publish = span("outbox publish");
        assertThat(publish.getTraceId()).isEqualTo("0af7651916cd43dd8448eb211c80319c");
        assertThat(publish.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }

    @Test
    void rowWithoutTraceParentIsSentWithoutASpan() {
        String result = tracing.send(null, "seats.release", Duration.ZERO,
                () -> CompletableFuture.completedFuture("acked")).join();

        assertThat(result).isEqualTo("acked");
        assertThat(exporter.getFinishedSpanItems()).isEmpty();
    }

    @Test
    void disabledTracingStoresNothing() {
        assertThat(OutboxTracing.disabled().currentTraceParent()).isNull();
    }

    private SpanData span(String name) {
        return exporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no span named " + name));
    }
}
