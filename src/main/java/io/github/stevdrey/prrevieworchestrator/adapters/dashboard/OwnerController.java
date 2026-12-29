package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import static io.github.stevdrey.prrevieworchestrator.adapters.dashboard.OperatorHttp.response;

import io.github.stevdrey.prrevieworchestrator.application.OwnerControls;
import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.domain.ReviewConflict;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore.Login;
import io.github.stevdrey.prrevieworchestrator.ports.PullRequestHead;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(prefix = "orchestrator.owner", name = "enabled", havingValue = "true")
public class OwnerController {
    private final OwnerControls controls;
    private final boolean connected;
    private final String css;

    public OwnerController(OwnerControlStore store, Optional<PullRequestHead> heads) throws IOException {
        connected = heads.isPresent();
        controls = new OwnerControls(store, heads.orElse(pr -> { throw new IllegalStateException(); }));
        css = new ClassPathResource("dashboard.css").getContentAsString(StandardCharsets.UTF_8)
                + new ClassPathResource("owner.css").getContentAsString(StandardCharsets.UTF_8);
    }

    @RequestMapping(path = "/operator/owner/{installation}/{repository}/{number}",
            method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<String> handle(HttpServletRequest request, @PathVariable("installation") long installation,
            @PathVariable("repository") long repository, @PathVariable("number") int number) {
        if (!OperatorHttp.protectedConnection(request)) return response(403).build();
        try {
            var credentials = OperatorHttp.credential(request);
            var login = new Login(credentials.actor(), credentials.digest());
            var pr = new PullRequestId(new RepositoryScope(installation, repository), number);
            var form = new OwnerForm(login, pr);
            String path = "/operator/owner/" + installation + "/" + repository + "/" + number;
            if ("POST".equals(request.getMethod())) {
                var command = form.parse(request);
                var outcome = controls.submit(login, pr, command);
                if (outcome == Outcome.APPLIED) return response(303).header("Location", path).build();
                return response(outcome == Outcome.HEAD_UNAVAILABLE ? 503 : 409)
                        .body(outcome.name() + " — No change applied. Refresh owner controls and check the audit trail.");
            }
            var after = request.getParameterValues("after");
            if (request.getParameterMap().size() != (after == null ? 0 : 1)
                    || after != null && after.length != 1) return response(400).build();
            var view = controls.read(login, pr, after == null ? null : UUID.fromString(after[0]));
            var nonce = UUID.randomUUID().toString();
            return response(200).header("Content-Type", "text/html;charset=UTF-8")
                    .header("Content-Security-Policy", "default-src 'none'; style-src 'nonce-" + nonce
                            + "'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
                    .body(new OwnerPage(form, path, view, connected).render(login.actor(), nonce, css));
        } catch (AuthorizationDenied denied) {
            return response(401).header("WWW-Authenticate", "Basic realm=\"Review owner\"").build();
        } catch (SecurityException denied) {
            return response(403).build();
        } catch (IllegalArgumentException invalid) {
            return response(400).build();
        } catch (ReviewConflict conflict) {
            return response(conflict.code() == ReviewConflict.Code.NOT_FOUND ? 404 : 409).build();
        } catch (RuntimeException unavailable) {
            return response(503).build();
        }
    }
}
