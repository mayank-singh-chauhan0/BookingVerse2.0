package dev.flashseat.catalog.common;

import java.util.List;
import java.util.function.Function;

import org.springframework.data.domain.Page;

/**
 * A stable JSON shape for paged lists.
 *
 * <p>Why not return Spring Data's {@code Page} directly? Its JSON form is an
 * internal detail of Spring Data (it has changed between versions, and Spring
 * now logs a warning when you serialize it). Our API contract shouldn't change
 * because a library did.
 */
public record PageResponse<T>(List<T> content, int page, int size, long totalElements, int totalPages) {

    public static <E, T> PageResponse<T> of(Page<E> page, Function<E, T> mapper) {
        return new PageResponse<>(page.getContent().stream().map(mapper).toList(),
                page.getNumber(), page.getSize(), page.getTotalElements(), page.getTotalPages());
    }
}
