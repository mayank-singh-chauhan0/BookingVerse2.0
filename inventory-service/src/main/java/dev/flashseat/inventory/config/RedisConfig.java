package dev.flashseat.inventory.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import dev.flashseat.inventory.seat.stream.SeatChangeRelay;

/**
 * Subscribes this instance to the seat-change channel. The container keeps one
 * dedicated Redis connection for the subscription and re-subscribes by itself
 * after a Redis restart.
 */
@Configuration
public class RedisConfig {

    @Bean
    RedisMessageListenerContainer seatChangeListenerContainer(RedisConnectionFactory connectionFactory,
                                                              SeatChangeRelay relay) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(relay, new ChannelTopic(SeatChangeRelay.CHANNEL));
        return container;
    }
}
