package com.tomato.common;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(ErrorBody error) {

    public static ApiError of(String code, String message, int status, String path) {
        return new ApiError(new ErrorBody(code, message, status, path, Instant.now(), List.of()));
    }

    public static ApiError of(String code, String message, int status, String path, List<FieldViolation> details) {
        return new ApiError(new ErrorBody(code, message, status, path, Instant.now(), details));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorBody(
            String code,
            String message,
            int status,
            String path,
            Instant timestamp,
            List<FieldViolation> details
    ) {}

    public record FieldViolation(String field, String message) {}
}
