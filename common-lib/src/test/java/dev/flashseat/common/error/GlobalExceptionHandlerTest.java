package dev.flashseat.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void notFoundBecomes404ProblemDetail() {
        ResponseEntity<ProblemDetail> response =
                handler.handleFlashSeat(new ResourceNotFoundException("Show", "s-55"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        ProblemDetail body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.getType()).isEqualTo(URI.create("https://flashseat.dev/errors/not-found"));
        assertThat(body.getTitle()).isEqualTo("Show not found");
        assertThat(body.getDetail()).isEqualTo("Show with id 's-55' was not found");
    }

    @Test
    void conflictBecomes409WithCustomType() {
        ResponseEntity<ProblemDetail> response = handler.handleFlashSeat(
                new ConflictException("seats-unavailable", "Seats unavailable", "Seat A-12 is held"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody().getType())
                .isEqualTo(URI.create("https://flashseat.dev/errors/seats-unavailable"));
    }

    @Test
    void unexpectedErrorsDoNotLeakInternalDetails() {
        ResponseEntity<ProblemDetail> response =
                handler.handleUnexpected(new IllegalStateException("SQL syntax error near 'show_seat'"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody().getDetail()).doesNotContain("SQL", "show_seat");
    }
}
