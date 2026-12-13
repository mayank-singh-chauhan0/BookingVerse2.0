package dev.flashseat.common.messaging;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.context.annotation.Import;

/**
 * Put this on a service's main class to get the shared messaging
 * infrastructure: outbox writer + relay, inbox, Kafka error handling, ShedLock.
 *
 * <p>Why an explicit annotation and not auto-configuration? Because it needs
 * tables (outbox_event, processed_event, shedlock) that the service must create
 * with its own Flyway migrations. Opting in on purpose, next to those
 * migrations, is clearer than beans appearing "by magic" because a jar is on
 * the classpath.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Import(MessagingConfiguration.class)
public @interface EnableFlashSeatMessaging {
}
