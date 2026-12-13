package dev.flashseat.common.error;

import org.springframework.http.HttpStatus;

/** 404: the requested resource (event, show, booking, ...) does not exist. */
public class ResourceNotFoundException extends FlashSeatException {

    public ResourceNotFoundException(String resource, Object id) {
        super(HttpStatus.NOT_FOUND, "not-found", resource + " not found",
                resource + " with id '" + id + "' was not found");
    }
}
