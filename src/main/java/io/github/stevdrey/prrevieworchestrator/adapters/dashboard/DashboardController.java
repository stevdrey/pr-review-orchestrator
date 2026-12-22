package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.Sha256;
import io.github.stevdrey.prrevieworchestrator.ports.OperatorDashboard;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "orchestrator.dashboard", name = "enabled", havingValue = "true")
public class DashboardController {
    private static final Pattern CREDENTIAL = Pattern.compile("([1-9][0-9]{0,18}):([0-9a-f]{64})");
    private static final Set<String> FILTERS = Set.of("installation", "repository", "before");
    private final OperatorDashboard dashboard;
    private final String css;

    public DashboardController(OperatorDashboard dashboard) throws IOException {
        this.dashboard = dashboard;
        this.css = new ClassPathResource("dashboard.css").getContentAsString(StandardCharsets.UTF_8);
    }

    @GetMapping("/operator/dashboard/")
    public ResponseEntity<String> view(HttpServletRequest request) {
        // Never challenge for browser credentials over a cleartext network connection.
        if (!request.isSecure() && !isLoopback(request.getRemoteAddr())) return response(403).build();
        long actor;
        String digest;
        try {
            var headers = request.getHeaders("Authorization");
            String value = headers.hasMoreElements() ? headers.nextElement() : "";
            if (headers.hasMoreElements() || value.length() > 128 || !value.regionMatches(true, 0, "Basic ", 0, 6))
                throw new AuthorizationDenied();
            var match = CREDENTIAL.matcher(new String(Base64.getDecoder().decode(value.substring(6)),
                    StandardCharsets.US_ASCII));
            if (!match.matches()) throw new AuthorizationDenied();
            actor = Long.parseLong(match.group(1));
            digest = Sha256.hex(match.group(2).getBytes(StandardCharsets.US_ASCII));
        } catch (AuthorizationDenied | IllegalArgumentException invalid) {
            return challenge();
        }

        Long installation;
        Long repository;
        Integer before;
        try {
            if (!FILTERS.containsAll(request.getParameterMap().keySet())) return response(400).build();
            installation = filter(request, "installation");
            repository = filter(request, "repository");
            Long cursor = filter(request, "before");
            before = cursor == null ? null : Math.toIntExact(cursor);
            if ((repository != null && installation == null) || (before != null && repository == null))
                return response(400).build();
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return response(400).build();
        }

        try {
            var snapshot = dashboard.read(actor, digest, installation, repository, before);
            var nonce = UUID.randomUUID().toString();
            return response(200).header("Content-Type", "text/html;charset=UTF-8")
                    .header("Content-Security-Policy", "default-src 'none'; style-src 'nonce-" + nonce
                            + "'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
                    .body(new DashboardPage().render(snapshot, before, nonce, css));
        } catch (AuthorizationDenied denied) {
            return challenge();
        } catch (RuntimeException unavailable) {
            return response(503).build();
        }
    }

    private boolean isLoopback(String address) {
        return "127.0.0.1".equals(address) || "::1".equals(address) || "0:0:0:0:0:0:0:1".equals(address);
    }

    private Long filter(HttpServletRequest request, String name) {
        var values = request.getParameterValues(name);
        if (values == null) return null;
        if (values.length != 1 || !values[0].matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
        return Long.valueOf(values[0]);
    }

    private ResponseEntity<String> challenge() {
        return response(401).header("WWW-Authenticate", "Basic realm=\"Review dashboard\"").build();
    }

    private ResponseEntity.BodyBuilder response(int status) {
        return ResponseEntity.status(status).header("Cache-Control", "private, no-store")
                .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
                .header("Cross-Origin-Resource-Policy", "same-origin").header("X-Frame-Options", "DENY");
    }
}
