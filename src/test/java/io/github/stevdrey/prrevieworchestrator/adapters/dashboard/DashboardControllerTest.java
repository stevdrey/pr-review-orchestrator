package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class DashboardControllerTest {
    @Test
    void rejectsCleartextNetworkRequestsAndAmbiguousCredentialsBeforeDatabaseAccess() throws IOException {
        var controller = new DashboardController((actor, digest, installation, repository, before) -> {
            throw new AssertionError("Unexpected dashboard access");
        }, false);
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        request.addHeader("X-Forwarded-Proto", "https");
        var response = controller.view(request);
        assertThat(response.getStatusCode().value()).isEqualTo(403);
        assertThat(response.getHeaders().containsHeader("WWW-Authenticate")).isFalse();

        request.setSecure(true);
        request.addHeader("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                ("17:" + "a".repeat(64)).getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        request.addHeader("Authorization", "Basic other");
        assertThat(controller.view(request).getStatusCode().value()).isEqualTo(401);
    }
}
