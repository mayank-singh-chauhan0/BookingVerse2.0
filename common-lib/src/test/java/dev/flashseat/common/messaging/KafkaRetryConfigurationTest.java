package dev.flashseat.common.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;

class KafkaRetryConfigurationTest {

    /** Guards against the Stage 8 deadlock: pinned virtual listener threads froze booking-service. */
    @Test
    @SuppressWarnings("unchecked")
    void listenersRunOnPlatformThreads() throws Exception {
        ConcurrentMessageListenerContainer<Object, Object> container = new ConcurrentMessageListenerContainer<>(
                mock(ConsumerFactory.class), new ContainerProperties("some.topic"));

        new KafkaRetryConfiguration().platformThreadListeners().configure(container);

        CompletableFuture<Boolean> virtual = new CompletableFuture<>();
        container.getContainerProperties().getListenerTaskExecutor()
                .execute(() -> virtual.complete(Thread.currentThread().isVirtual()));
        assertThat(virtual.get(5, TimeUnit.SECONDS)).isFalse();
    }
}