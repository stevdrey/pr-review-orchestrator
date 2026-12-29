package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import io.github.stevdrey.prrevieworchestrator.domain.RepositoryScope;
import io.github.stevdrey.prrevieworchestrator.ports.OperatorDashboard.*;
import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.stream.Collectors;
import org.springframework.web.util.HtmlUtils;

/** Server-rendered, script-free page. All links contain only validated numeric IDs and cursors. */
final class DashboardPage {
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd MMM yyyy · HH:mm:ss 'UTC'",
            Locale.ENGLISH).withZone(ZoneOffset.UTC);

    String render(Snapshot page, Integer before, String nonce, String css, boolean ownerEnabled) {
        var selected = page.selected();
        var usage = page.usage();
        var reviews = page.reviews().stream().map(pr -> review(pr, ownerEnabled ? selected : null)).collect(Collectors.joining());
        var alerts = page.alerts().stream().map(this::alert).collect(Collectors.joining());
        String base = link(selected);
        String refresh = base + (before == null ? "" : "&amp;before=" + before);
        return String.format(Locale.ENGLISH, """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>Operator dashboard · Review Orchestrator</title><style nonce="%s">%s</style></head>
                <body><header><div class="wrap bar">
                <svg width="32" height="32" viewBox="0 0 32 32" aria-hidden="true">
                  <rect width="32" height="32" rx="9" fill="#5446cc"/>
                  <g stroke="white" stroke-width="2" fill="none"><path d="M10 10v12m0-3q12 0 12-8"/>
                  <circle cx="10" cy="8" r="2.4"/><circle cx="22" cy="9" r="2.4"/><circle cx="10" cy="24" r="2.4"/></g>
                </svg><strong>Review Orchestrator</strong><span class="mode">Read only</span>
                <a class="refresh" href="%s">↻ &nbsp;Refresh</a></div></header>
                <div class="wrap layout"><aside>%s</aside>
                <main><div class="eyebrow">Operator dashboard</div><h1>Repository %d</h1>
                <p>Installation %d &nbsp; / &nbsp; Local snapshot &nbsp; %s</p>
                <section><h2>Daily usage <small>UTC · All PRs and heads</small></h2>
                <div class="metrics">
                <div>Measured USD<b>%s</b><small>Terminal reports</small></div>
                <div>Budget used · USD<b>%s</b><small>Includes holds</small></div>
                <div>Tokens charged<b>%,d</b><small>Includes holds</small></div>
                <div>Unsettled attempts<b>%,d</b><small>Awaiting reconciliation</small></div>
                </div></section>
                <section><h2>Alerts <span class="count">%d</span>%s</h2>
                <div class="panel">%s</div></section>
                <section><h2>Pull requests <small>Highest number first</small></h2>
                <div class="panel">%s</div>
                <div class="pages">%s%s</div></section>
                <footer>PR costs cover all heads today in UTC. A dash means no measured cost is available.
                Only metered attempts are included. Native Codex billing is unverified.</footer>
                </main></div></body></html>
                """, nonce, css, refresh, navigation(page), selected.repositoryId(), selected.installationId(),
                TIME.format(page.observedAt()), usd(usage.measuredMicros()), usd(usage.chargedMicros()),
                usage.chargedTokens().toBigIntegerExact(), usage.unresolved(), page.alertCount(),
                page.alertCount() > page.alerts().size() ? "<small>Showing 10 · Active holds first</small>" : "",
                alerts.isEmpty() ? "<p>No alerts for this repository.</p>" : alerts,
                reviews.isEmpty() ? "<p>No tracked pull requests on this page.</p>" : reviews,
                before == null ? "" : "<a href=\"" + base + "\">First page</a>",
                page.more() ? "<a href=\"" + base + "&amp;before=" + page.reviews().getLast().number()
                        + "\">Older PRs →</a>" : "");
    }

    private String navigation(Snapshot page) {
        var installations = new StringBuilder("<nav aria-label=\"Installations\"><h2>Installations</h2>");
        var repositories = new StringBuilder("<nav aria-label=\"Repositories\"><h2>Repositories</h2>");
        long previous = 0;
        for (var scope : page.choices()) {
            boolean active = scope.installationId() == page.selected().installationId();
            if (previous != scope.installationId()) {
                previous = scope.installationId();
                installations.append(choice("?installation=" + previous, previous, active));
            }
            if (active) repositories.append(choice(link(scope), scope.repositoryId(), scope.equals(page.selected())));
        }
        return installations.append("</nav>").append(repositories).append("</nav>").toString();
    }

    private String choice(String href, long id, boolean active) {
        return "<a href=\"" + href + "\"" + (active ? " aria-current=\"true\"" : "") + ">" + id + "</a>";
    }

    private String link(RepositoryScope scope) {
        return "?installation=" + scope.installationId() + "&amp;repository=" + scope.repositoryId();
    }

    private String review(Review pr, RepositoryScope ownerScope) {
        String controls = ownerScope == null ? "" : "<a class=\"refresh\" href=\"/operator/owner/"
                + ownerScope.installationId() + "/" + ownerScope.repositoryId() + "/" + pr.number()
                + "\">Owner controls →</a>";
        return String.format(Locale.ENGLISH, """
                <article><div class="title"><strong>#%d</strong>%s%s%s%s</div>
                <div class="sha">Head <code>%s</code></div>
                <div class="facts"><span>Requests on SHA <b>%d</b></span><span>Measured USD <b>%s</b></span>
                <span>Budget used · USD <b>%s</b></span></div>%s</article>
                """, pr.number(), badge("", pr.state()), badge("CI · ", pr.ci()),
                pr.intervention() == null ? "" : badge("", pr.intervention()), controls, escape(pr.head()), pr.requests(),
                usd(pr.usage().measuredMicros()), usd(pr.usage().chargedMicros()), findings(pr));
    }

    private String findings(Review pr) {
        if (pr.findings().isEmpty()) return "<small>No retained findings</small>";
        var rows = new StringBuilder();
        long inline = 0, general = 0, pending = 0;
        for (var group : pr.findings()) {
            if ("REVIEW".equals(group.kind()) || "ISSUE_COMMENT".equals(group.kind())) general += group.count();
            else inline += group.count();
            if ("OPEN".equals(group.status()) || "ACKNOWLEDGED".equals(group.status())) pending += group.count();
            rows.append(String.format(Locale.ENGLISH, "<li>%d × %s · %s · %s</li>", group.count(), escape(group.kind()),
                    escape(group.severity()), escape(group.status())));
        }
        return String.format(Locale.ENGLISH, """
                <details><summary>Findings &nbsp; %d inline · %d general · %d pending</summary>
                <ul>%s</ul><small>Includes retained findings from previous heads.</small></details>
                """, inline, general, pending, rows);
    }

    private String alert(Alert alert) {
        return """
                <div class="alert"><div class="title"><strong>%s</strong>%s<span>%s</span><small>%s</small></div>
                %s</div>
                """.formatted(escape(alert.type()), alert.number() == null ? "" : "#" + alert.number(),
                alert.reason() == null ? "" : escape(alert.reason()),
                alert.since() == null ? "Time unknown" : TIME.format(alert.since()),
                alert.head() == null ? "" : "<code>" + escape(alert.head()) + "</code>");
    }

    private String badge(String prefix, String value) {
        String color = switch (value) {
            case "PASSED", "READY_FOR_HUMAN" -> "green";
            case "FAILED", "ACTION_REQUIRED", "ITERATION_LIMIT", "NO_PROGRESS" -> "red";
            case "REVIEWING", "DEEP_REVIEW", "WAITING_FOR_REVIEW" -> "blue";
            default -> "gray";
        };
        return "<span class=\"badge " + color + "\">" + prefix + escape(value) + "</span>";
    }

    private String usd(BigDecimal micros) {
        return micros == null ? "—" : micros.movePointLeft(6).setScale(6).toPlainString();
    }

    private String escape(String value) {
        return HtmlUtils.htmlEscape(value);
    }
}
