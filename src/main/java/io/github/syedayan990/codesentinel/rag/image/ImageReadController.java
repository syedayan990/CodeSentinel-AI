package io.github.syedayan990.codesentinel.rag.image;

import io.github.syedayan990.codesentinel.common.ApiException;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import io.github.syedayan990.codesentinel.observability.CodeSentinelMetrics;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

@RestController
@RequestMapping("/api/chat/image-read")
public class ImageReadController {

    public record ImageInputInfo(boolean enabled) {
    }

    public record ImageReadResponse(String text) {
    }

    private final ImageReader reader;
    private final ChatRateLimiter rateLimiter;
    private final CodeSentinelMetrics metrics;

    public ImageReadController(ImageReader reader, ChatRateLimiter rateLimiter, CodeSentinelMetrics metrics) {
        this.reader = reader;
        this.rateLimiter = rateLimiter;
        this.metrics = metrics == null ? CodeSentinelMetrics.NOOP : metrics;
    }

    @GetMapping
    public ImageInputInfo info() {
        return new ImageInputInfo(reader.enabled());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImageReadResponse read(@AuthenticationPrincipal Jwt jwt,
                                  @RequestParam(value = "image", required = false) MultipartFile image) {
        if (!reader.enabled()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "IMAGE_INPUT_DISABLED",
                    "Image input is not enabled on this server.");
        }
        long userId = userIdFrom(jwt);
        try {
            rateLimiter.acquire(userId);
        } catch (RateLimitExceededException e) {
            metrics.imageRead("rate_limited");
            throw e;
        }
        if (image == null || image.isEmpty()) {
            metrics.imageRead("invalid_image");
            throw ImageValidator.invalid();
        }
        byte[] bytes;
        try {
            bytes = image.getBytes();
        } catch (IOException e) {
            metrics.imageRead("invalid_image");
            throw ImageValidator.invalid();
        }
        return new ImageReadResponse(reader.read(userId, bytes));
    }

    static long userIdFrom(Jwt jwt) {
        String subject = jwt == null ? null : jwt.getSubject();
        try {
            long id = Long.parseLong(subject);
            if (id > 0) {
                return id;
            }
        } catch (NumberFormatException ignored) {
            // fall through
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_TOKEN", "Authentication token is invalid.");
    }
}
