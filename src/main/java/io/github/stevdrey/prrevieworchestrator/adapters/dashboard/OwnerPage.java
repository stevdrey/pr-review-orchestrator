package io.github.stevdrey.prrevieworchestrator.adapters.dashboard;

import static io.github.stevdrey.prrevieworchestrator.adapters.dashboard.DashboardPage.TIME;
import static io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Action.*;
import static org.springframework.web.util.HtmlUtils.htmlEscape;

import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Action;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Intent;
import io.github.stevdrey.prrevieworchestrator.domain.OwnerCommand.Outcome;
import io.github.stevdrey.prrevieworchestrator.domain.PullRequestReview.State;
import io.github.stevdrey.prrevieworchestrator.ports.OwnerControlStore.*;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Collectors;

/** Owner-only page. User-entered reasons are escaped and never included in the viewer dashboard. */
record OwnerPage(OwnerForm form, String path, View view, boolean connected) {
    String render(long actor, String nonce, String css) {
        var review = view.review();
        var pr = review.pr();
        String findings = view.findings().stream().map(this::finding).collect(Collectors.joining());
        String history = view.history().stream().map(this::entry).collect(Collectors.joining());
        return String.format(Locale.ROOT, """
                <!doctype html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>Owner controls · PR #%d</title><style nonce="%s">%s</style></head>
                <body><header><div class="wrap bar"><strong>Review Orchestrator</strong>
                <span class="badge blue">Owner %d</span><a class="refresh" href="%s">↻ &nbsp;Refresh</a></div></header>
                <main class="wrap owner"><div class="eyebrow">Owner controls</div>
                <h1>Pull request #%d</h1>
                <p>Repository %d &nbsp; / &nbsp; Installation %d &nbsp; · &nbsp; Access until %s</p>
                <div class="facts"><span class="badge blue">%s</span><span>CI <b>%s</b></span>
                <span>Version <b>%d</b></span><code>%s</code></div>
                %s<p>Each decision needs a reason visible to repository owners. Omit secrets and source code.</p>
                <div class="columns"><div>
                <section><h2>Review controls</h2><div class="panel">%s%s</div></section>
                <section><h2>Findings <span class="count">%d</span></h2>
                <p>Only unambiguous, normalized findings are listed. Check the source before acting.
                Acknowledgment keeps a finding pending. Dismissal records a decision without verifying a fix.</p>
                <div class="panel">%s</div>%s</section></div>
                <section><h2>Audit trail <small>Latest 20 decisions</small></h2>
                <p>This PR and repository switch changes. Expand an entry to inspect its commit and command.</p>
                <div class="panel">%s</div></section></div>
                <footer>Local decisions only. Review policy, CI, budgets and human merge approval remain in force.</footer>
                </main></body></html>
                """, pr.number(), nonce, css, actor, path, pr.number(), pr.scope().repositoryId(), pr.scope().installationId(),
                TIME.format(view.expires()), review.state(), review.ci(), review.version(), review.headSha(),
                connected ? "" : "<div class=\"alert\">GitHub head checks unavailable. Resume and finding decisions are disabled.</div>",
                lifecycle(), emergency(), view.findings().size(),
                findings.isEmpty() ? "<p>No eligible findings on this page.</p>" : findings,
                view.next() == null ? "" : "<a class=\"pages\" href=\"?after=" + view.next() + "\">Next findings →</a>",
                history.isEmpty() ? "<p>No owner decisions yet.</p>" : history);
    }

    private String lifecycle() {
        var review = view.review();
        if (review.state() != State.PAUSED) {
            return "<article><h3>PR review</h3><p>Pause this PR and retain its current review stage.</p>"
                    + decision(PAUSE, null, null, "Pause PR") + "</article>";
        }
        var html = new StringBuilder("<article><h3>PR paused</h3><p>Resume target <b>")
                .append(review.resumeState()).append("</b>");
        if (review.intervention() != null) html.append(" · ").append(review.intervention());
        html.append("</p>");
        boolean held = view.policyHeld() || view.reviews().stopped();
        if (held) html.append("<p>Release repository holds before resuming.</p>");
        var approval = view.approval();
        if (approval != null) {
            html.append("<p>One use until ").append(TIME.format(approval.until())).append("</p>");
            if (!held) html.append(decision(RESUME, approval.id(), null, "Resume PR"));
            html.append(decision(CANCEL_APPROVAL, approval.id(), null, "Revoke approval"));
        } else if (!held) {
            html.append("<p>Approve one resume for up to five minutes. Confirm it here in a separate step.</p>")
                    .append(decision(APPROVE_RESUME, null, null, "Approve resume"));
        }
        return html.append("</article>").toString();
    }

    private String emergency() {
        boolean stopped = view.reviews().stopped();
        return "<article><h3>Repository emergency stop &nbsp; "
                + (stopped ? "<span class=\"badge red\">Active</span>" : "<span class=\"badge gray\">Off</span>")
                + "</h3><p>Blocks new review sends, finding publication and repair attempts across all PRs"
                + " in this installation and repository. In-flight calls can finish.</p>"
                + (view.policyHeld() ? "<p><b>A separate repository policy hold is active.</b></p>" : "")
                + decision(stopped ? RESTORE_REVIEWS : STOP_REVIEWS, view.reviews().id(), null,
                        stopped ? "Release emergency stop" : "Stop repository reviews") + "</article>";
    }

    private String finding(Finding finding) {
        String actions = "";
        if ("OPEN".equals(finding.status())) {
            actions = decision(ACKNOWLEDGE, finding.id(), finding.snapshot(), "Acknowledge");
        }
        if ("OPEN".equals(finding.status()) || "ACKNOWLEDGED".equals(finding.status())) {
            actions += decision(DISMISS, finding.id(), finding.snapshot(), "Dismiss");
        }
        return """
                <article><div class="title"><b>%s</b> %s <span class="badge gray">%s</span></div>
                <div class="sha">Finding <code>%s</code></div><div class="sha">Snapshot <code>%s</code></div>
                %s</article>
                """.formatted(htmlEscape(finding.kind()), htmlEscape(finding.severity()), htmlEscape(finding.status()),
                finding.id(), finding.snapshot(), actions);
    }

    private String decision(Action action, UUID target, UUID snapshot, String label) {
        if (!connected && action.needsRemoteHead()) return "";
        var review = view.review();
        var intent = new Intent(UUID.randomUUID(), review.headSha(), review.version(), action, target, snapshot);
        return """
                <details class="decision"><summary>%s</summary>
                <form method="post" action="%s" autocomplete="off">%s
                <label>Reason<input name="reason" required maxlength="240" pattern=".*\\S.*"></label>
                <button type="submit" class="%s">%s</button></form></details>
                """.formatted(label, path, form.fields(intent),
                action == STOP_REVIEWS || action == DISMISS ? "danger" : "", label);
    }

    private String entry(Entry entry) {
        return """
                <article><div class="title"><b>%s</b><span class="badge %s">%s</span></div>
                <small>PR #%d · Owner %d · %s</small>
                <p class="reason" dir="auto">%s</p>
                <details><summary>Version %d · Evidence</summary><div class="sha">Head <code>%s</code></div>
                <div class="sha">Command <code>%s</code></div>%s</details></article>
                """.formatted(entry.action(), entry.outcome() == Outcome.APPLIED ? "green" : "red", entry.outcome(),
                entry.number(), entry.actor(), TIME.format(entry.when()), htmlEscape(entry.reason()), entry.version(),
                entry.head(), entry.command(), entry.target() == null ? ""
                        : "<div class=\"sha\">Target <code>" + entry.target() + "</code></div>");
    }
}
