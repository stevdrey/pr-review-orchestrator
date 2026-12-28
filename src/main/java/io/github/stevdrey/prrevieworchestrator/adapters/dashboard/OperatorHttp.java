package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import io.github.stevdrey.prrevieworchestrator.domain.AuthorizationDenied;
import io.github.stevdrey.prrevieworchestrator.domain.Sha256;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;

/** Shared HTTP protections. The two routes use independent realms and grant tables. */
final class OperatorHttp {
    private static final Pattern CREDENTIAL = Pattern.compile("([1-9][0-9]{0,18}):([0-9a-f]{64})");
    private OperatorHttp() {}

    record Credential(long actor, String digest) {
        @Override public String toString() { return "Credential [REDACTED]"; }
    }

    static boolean protectedConnection(HttpServletRequest request) {
        String address = request.getRemoteAddr();
        return request.isSecure() || "127.0.0.1".equals(address) || "::1".equals(address)
                || "0:0:0:0:0:0:0:1".equals(address);
    }

    static Credential credential(HttpServletRequest request) {
        try {
            var headers = request.getHeaders("Authorization");
            String value = headers.hasMoreElements() ? headers.nextElement() : "";
            if (headers.hasMoreElements() || value.length() > 128 || !value.regionMatches(true, 0, "Basic ", 0, 6))
                throw new AuthorizationDenied();
            var match = CREDENTIAL.matcher(new String(Base64.getDecoder().decode(value.substring(6)),
                    StandardCharsets.US_ASCII));
            if (!match.matches()) throw new AuthorizationDenied();
            return new Credential(Long.parseLong(match.group(1)), Sha256.hex(match.group(2).getBytes(StandardCharsets.US_ASCII)));
        } catch (IllegalArgumentException invalid) {
            throw new AuthorizationDenied();
        }
    }

    static ResponseEntity.BodyBuilder response(int status) {
        return ResponseEntity.status(status).header("Cache-Control", "private, no-store")
                .header("Referrer-Policy", "no-referrer").header("X-Content-Type-Options", "nosniff")
                .header("Cross-Origin-Resource-Policy", "same-origin").header("X-Frame-Options", "DENY");
    }
}
