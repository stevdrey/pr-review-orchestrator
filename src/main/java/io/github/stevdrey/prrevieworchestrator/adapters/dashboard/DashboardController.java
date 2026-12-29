package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import static io.github.stevdrey.prrevieworchestrator.adapters.dashboard.OperatorHttp.response;

import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.ports.OperatorDashboard;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "orchestrator.dashboard", name = "enabled", havingValue = "true")
public class DashboardController {
    private static final Set<String> FILTERS = Set.of("installation", "repository", "before");
    private final OperatorDashboard dashboard;
    private final String css;
    private final boolean ownerEnabled;

    public DashboardController(OperatorDashboard dashboard,
            @Value("${orchestrator.owner.enabled:false}") boolean ownerEnabled) throws IOException {
        this.dashboard = dashboard;
        this.ownerEnabled = ownerEnabled;
        this.css = new ClassPathResource("dashboard.css").getContentAsString(StandardCharsets.UTF_8);
    }

    @GetMapping("/operator/dashboard/")
    public ResponseEntity<String> view(HttpServletRequest request) {
        // Never challenge for browser credentials over a cleartext network connection.
        if (!OperatorHttp.protectedConnection(request)) return response(403).build();
        OperatorHttp.Credential credentials;
        try {
            credentials = OperatorHttp.credential(request);
        } catch (AuthorizationDenied invalid) {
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
            var snapshot = dashboard.read(credentials.actor(), credentials.digest(), installation, repository, before);
            var nonce = UUID.randomUUID().toString();
            return response(200).header("Content-Type", "text/html;charset=UTF-8")
                    .header("Content-Security-Policy", "default-src 'none'; style-src 'nonce-" + nonce
                            + "'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'")
                    .body(new DashboardPage().render(snapshot, before, nonce, css, ownerEnabled));
        } catch (AuthorizationDenied denied) {
            return challenge();
        } catch (RuntimeException unavailable) {
            return response(503).build();
        }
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
}
