package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Action;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Intent;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestId;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore.Login;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** A browser can resend Basic credentials cross-site. Require a form signed for this login, PR and intent. */
final class OwnerForm {
    private static final Set<String> FIELDS = Set.of("intent", "csrf", "reason");
    private final String scope;
    private final SecretKeySpec key;

    OwnerForm(Login login, PullRequestId pr) {
        scope = "owner:" + login.actor() + ":" + pr.scope().installationId() + ":" + pr.scope().repositoryId()
                + ":" + pr.number() + ":";
        key = new SecretKeySpec(HexFormat.of().parseHex(login.digest()), "HmacSHA256");
    }

    String fields(Intent intent) {
        String value = intent.action() + ":" + intent.id() + ":" + intent.head() + ":" + intent.version() + ":"
                + (intent.target() == null ? "" : intent.target()) + ":" + (intent.snapshot() == null ? "" : intent.snapshot());
        return """
                <input type="hidden" name="intent" value="%s">
                <input type="hidden" name="csrf" value="%s">
                """.formatted(value, HexFormat.of().formatHex(sign(value)));
    }

    OwnerCommand parse(HttpServletRequest request) {
        if (request.getQueryString() != null || request.getContentLengthLong() < 1 || request.getContentLengthLong() > 4096
                || !"application/x-www-form-urlencoded".equalsIgnoreCase(request.getContentType())
                || !request.getParameterMap().keySet().equals(FIELDS)
                || FIELDS.stream().anyMatch(name -> request.getParameterValues(name).length != 1)) {
            throw new IllegalArgumentException();
        }
        var site = request.getHeader("Sec-Fetch-Site");
        String value = request.getParameter("intent");
        String csrf = request.getParameter("csrf");
        if (site != null && !"same-origin".equals(site) || !csrf.matches("[a-f0-9]{64}")
                || !MessageDigest.isEqual(sign(value), HexFormat.of().parseHex(csrf))) throw new SecurityException();
        String[] parts = value.split(":", -1);
        var intent = new Intent(UUID.fromString(parts[1]), parts[2], Long.parseLong(parts[3]), Action.valueOf(parts[0]),
                parts[4].isEmpty() ? null : UUID.fromString(parts[4]), parts[5].isEmpty() ? null : UUID.fromString(parts[5]));
        return new OwnerCommand(intent, request.getParameter("reason"));
    }

    private byte[] sign(String value) {
        try {
            var mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            return mac.doFinal((scope + value).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException();
        }
    }
}
