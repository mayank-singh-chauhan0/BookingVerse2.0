package dev.flashseat.common.error;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runs the handler inside real Spring MVC request processing (no server, no
 * Spring Boot) to prove that CLIENT mistakes come back as 4xx, not 500.
 * This is the bug the first version of the handler had: its catch-all
 * {@code Exception} handler turned all of these into 500s.
 */
class GlobalExceptionHandlerMvcTest {

    @RestController
    static class TestController {
        record Body(String name) {
        }

        @GetMapping("/things/{id}")
        String get(@PathVariable UUID id) {
            return "ok";
        }

        @PostMapping("/things")
        String create(@RequestBody Body body) {
            return "ok";
        }

        @GetMapping("/secret")
        String secret() {
            throw new AccessDeniedException("not yours");
        }

        @GetMapping("/missing")
        String missing() {
            throw new ResourceNotFoundException("Show", "s-1");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new TestController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void invalidUuidInPathIs400() throws Exception {
        mvc.perform(get("/things/not-a-uuid"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void malformedJsonIs400() throws Exception {
        mvc.perform(post("/things").contentType(MediaType.APPLICATION_JSON).content("{ this is not json"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void wrongHttpMethodIs405() throws Exception {
        mvc.perform(delete("/things"))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void businessExceptionsKeepTheirStatusAndType() throws Exception {
        mvc.perform(get("/missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.type").value("https://flashseat.dev/errors/not-found"));
    }

    /**
     * The handler must NOT answer security exceptions (that would hide them as
     * 500s). It rethrows, so in a real app Spring Security's filter turns them
     * into 401/403. Without that filter here, the exception reaches the test.
     */
    @Test
    void securityExceptionsAreRethrownForSpringSecurity() {
        assertThatThrownBy(() -> mvc.perform(get("/secret")))
                .hasRootCauseInstanceOf(AccessDeniedException.class);
    }
}
