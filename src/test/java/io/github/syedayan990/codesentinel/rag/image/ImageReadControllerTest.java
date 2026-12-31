package io.github.syedayan990.codesentinel.rag.image;

import io.github.syedayan990.codesentinel.common.GlobalExceptionHandler;
import io.github.syedayan990.codesentinel.common.RateLimitExceededException;
import io.github.syedayan990.codesentinel.observability.CodeSentinelMetrics;
import io.github.syedayan990.codesentinel.rag.ratelimit.ChatRateLimiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Standalone MockMvc like ChatControllerTest; the reader and the rate limiter are mocks. */
@ExtendWith(MockitoExtension.class)
class ImageReadControllerTest {

    private static final byte[] BYTES = {(byte) 0x89, 'P', 'N', 'G'};

    @Mock
    private ImageReader reader;

    @Mock
    private ChatRateLimiter rateLimiter;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ImageReadController(reader, rateLimiter, CodeSentinelMetrics.NOOP))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
        signIn("42");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private static void signIn(String subject) {
        Jwt jwt = Jwt.withTokenValue("unit-test-placeholder").header("alg", "none").subject(subject).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    private ResultActions upload(String field) throws Exception {
        return mvc.perform(multipart("/api/chat/image-read").file(new MockMultipartFile(field, "x.png", "image/png", BYTES)));
    }

    @Test
    void theFlagSaysWhetherImageInputIsOn() throws Exception {
        when(reader.enabled()).thenReturn(false, true);
        mvc.perform(get("/api/chat/image-read")).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false));
        mvc.perform(get("/api/chat/image-read")).andExpect(jsonPath("$.enabled").value(true));
    }

    @Test
    void whenOffTheUploadIs404AndNothingIsCountedOrRead() throws Exception {
        when(reader.enabled()).thenReturn(false);
        upload("image").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("IMAGE_INPUT_DISABLED"));
        verifyNoInteractions(rateLimiter);
        verify(reader, never()).read(anyLong(), any());
    }

    @Test
    void theTextIsReturnedForTheSignedInUserAfterTheRateLimit() throws Exception {
        when(reader.enabled()).thenReturn(true);
        when(reader.read(42L, BYTES)).thenReturn("Text in image:\nNullPointerException");

        upload("image").andExpect(status().isOk()).andExpect(jsonPath("$.text").value("Text in image:\nNullPointerException"));

        InOrder order = inOrder(rateLimiter, reader);
        order.verify(rateLimiter).acquire(42L);
        order.verify(reader).read(42L, BYTES);
    }

    @Test
    void aMissingImageAnInvalidTokenOrTheRateLimitStopBeforeReading() throws Exception {
        when(reader.enabled()).thenReturn(true);
        upload("file").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_IMAGE"));

        doThrow(new RateLimitExceededException(30)).when(rateLimiter).acquire(42L);
        upload("image").andExpect(status().isTooManyRequests());

        signIn("not-a-number");
        upload("image").andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_TOKEN"));

        verify(reader, never()).read(anyLong(), any());
    }

    @Test
    void anUploadAboveTheMultipartLimitIs413() {
        ProblemDetail problem = new GlobalExceptionHandler().handleUploadTooLarge(
                new MaxUploadSizeExceededException(4 * 1024 * 1024));
        assertThat(problem.getStatus()).isEqualTo(413);
        assertThat(problem.getProperties()).containsEntry("code", "IMAGE_TOO_LARGE");
    }
}
