package in.CodeSentinel.CodeSentinel_AI.repos;

import in.CodeSentinel.CodeSentinel_AI.common.ApiException;

import org.springframework.http.HttpStatus;

import java.util.List;

/** Phase K: one page of a list endpoint. {@code page} starts at 0; {@code total} counts every item. */
public record PageResponse<T>(List<T> items, int page, int size, long total) {

    /** 400 {@code INVALID_PAGE} unless page >= 0 and 1 <= size <= max. */
    public static void check(int page, int size, int max) {
        if (page < 0 || size < 1 || size > max) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAGE",
                    "page must be 0 or more and size between 1 and " + max + ".");
        }
    }
}
