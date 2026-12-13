package dev.flashseat.common.autoconfigure;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Import;

import dev.flashseat.common.error.GlobalExceptionHandler;

/**
 * Auto-configuration: a service only needs to add common-lib as a
 * dependency, and these beans are registered with no extra code.
 *
 * <p>How Spring finds this class: it's listed in
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}.
 * Spring Boot reads that file from every jar on the classpath at startup.
 *
 * <p>{@code @ConditionalOnWebApplication(type = SERVLET)} means "only in Spring MVC
 * apps". The API gateway is a reactive (WebFlux) app, so it skips this, which
 * keeps servlet-only code out of the gateway.
 *
 * <p>{@code @ConditionalOnClass} is a second guard: GlobalExceptionHandler
 * extends a Spring MVC class, so only load it if Spring MVC is really there.
 * The string form is used because, in the gateway, that class doesn't exist and
 * a class literal would fail to load.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(name = "org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler")
@Import(GlobalExceptionHandler.class)
public class CommonWebAutoConfiguration {
}
