package support.explainable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Pattern;

/** Adds the latest controlled benchmark as explicitly separate evidence, never as the live test outcome. */
final class BenchmarkSummary {
    private BenchmarkSummary() { }

    static String section(Path directory) {
        if (!Files.isDirectory(directory)) return unavailable();
        try (var files = Files.list(directory)) {
            Path latest = files.filter(p -> p.getFileName().toString().matches("locator-benchmark-.*\\.html"))
                    .filter(Files::isRegularFile)
                    .filter(BenchmarkSummary::belongsToCurrentRun)
                    .max(Comparator.comparingLong(BenchmarkSummary::modified)).orElse(null);
            if (latest == null) return unavailable();
            String source = Files.readString(latest, StandardCharsets.UTF_8);
            var match = Pattern.compile("<article class='alert'[^>]*>(.*?)</article>", Pattern.DOTALL).matcher(source);
            if (!match.find()) return unavailable();
            String article = match.group(1);
            var metrics = Pattern.compile("data-correct='(\\d+)' data-false='(\\d+)' data-total='(\\d+)' data-applied='(\\d+)' data-unverified='(\\d+)' data-errors='(\\d+)'").matcher(article);
            if (!metrics.find()) return unavailable();
            long correct = Long.parseLong(metrics.group(1)), wrong = Long.parseLong(metrics.group(2));
            long applied = Long.parseLong(metrics.group(4));
            boolean incomplete = article.contains("INCOMPLETE OR FAILED")
                    || !metrics.group(5).equals("0") || !metrics.group(6).equals("0");
            var eligibility = Pattern.compile("data-eligible='(\\d+)' data-recovered='(\\d+)' data-missed='(\\d+)'").matcher(article);
            boolean coverage = eligibility.find();
            boolean missed = coverage && !eligibility.group(3).equals("0");
            String headline = incomplete ? "Resolve incomplete results before deciding"
                    : wrong > 0 ? "Keep automatic repairs restricted"
                    : applied == 0 ? "No repairs were tested"
                    : correct * 100.0 / applied < 95 ? "Recovery is below target"
                    : "Review safety before expanding use";
            String reason = incomplete ? "Some checks failed or remain unverified. Repeat them before making a rollout decision."
                    : wrong > 0 ? "A repair led to the wrong result. A passing live test does not make automatic reuse safe."
                    : applied == 0 ? "Use a controlled page change to check whether the framework can repair a broken locator."
                    : "These controlled tests alone cannot establish how reliably repairs will work in production.";

            StringBuilder out = new StringBuilder(STYLE).append("<section class='readiness'>")
                    .append("<header><b>CONTROLLED BENCHMARK</b><h2>").append(headline)
                    .append("</h2><p>").append(reason).append("</p></header>")
                    .append("<div class='results'>")
                    .append(metric("Verified repairs", rate(correct, applied), correct + " of " + applied + " applied", "Target: at least 95%"))
                    .append(metric("Incorrect repairs", Long.toString(wrong), rate(wrong, applied) + " of applied repairs", "Target: zero"));
            if (coverage) out.append(metric("Recovery coverage", eligibility.group(2) + " / " + eligibility.group(1),
                    "Recoverable cases fixed", "Missed: " + eligibility.group(3)));
            out.append("</div><h3>Improvement actions</h3><ol>");
            if (incomplete) action(out, "QA", "Investigate execution errors and repeat all incomplete checks.");
            action(out, "Tech lead", wrong > 0
                    ? "Test links that redirect after a click. If the wrong page opens, fail the check and withdraw the repair."
                    : "Retest misleading links. Verify the destination after every repair.");
            if (missed) action(out, "Automation team",
                    "Review missed cases where the page changed. Confirm the intended product and page before accepting a new locator.");
            action(out, "Architect", "Require a unique, safe match before clicking. Keep approval specific to the page and action.");
            action(out, "QA lead", "Test at least 100 independently designed changes before wider use. Check every safety case and track missed repairs.");
            out.append("</ol><details><summary>Proposed acceptance targets and evidence</summary>")
                    .append("<p>Project goals: at least 95% verified repairs, zero incorrect repairs and correct behavior on every safety case. These are not industry standards.</p>")
                    .append("<p>Controlled executions: ").append(metrics.group(3))
                    .append(" &middot; Unverified repairs: ").append(metrics.group(5))
                    .append(" &middot; Execution errors: ").append(metrics.group(6)).append("</p>")
                    .append("<p>Recovery precision ").append(rate(correct, applied))
                    .append(" includes all applied repairs in the denominator, even unverified ones. Coverage counts only cases labelled recoverable.</p>")
                    .append("<p>This benchmark was run separately from the live test. The run ID and revision match. Recommendations are rule-based.</p>")
                    .append("<p>Source: ").append(escape(latest.getFileName().toString())).append("</p>");
            return out.append("</details></section>").toString();
        } catch (IOException | NumberFormatException error) {
            return unavailable();
        }
    }

    private static String rate(long count, long applied) {
        return applied == 0 ? "Not measured" : String.format(java.util.Locale.ROOT, "%.1f%%", 100.0 * count / applied);
    }

    private static String metric(String label, String value, String note, String target) {
        return "<div><b>" + label + "</b><strong>" + value + "</strong>" + note + "<br>" + target + "</div>";
    }

    private static void action(StringBuilder out, String owner, String instruction) {
        out.append("<li><b>").append(owner).append("</b><span>").append(instruction).append("</span></li>");
    }

    private static final String STYLE = """
            <style>
            .readiness{margin:24px auto;border:1px solid #cfdce5;border-radius:14px;overflow:hidden;
              font:15px/1.5 Arial,sans-serif;color:#163047;background:white;overflow-wrap:anywhere}
            .readiness header{background:#102e46;color:white;padding:22px 24px}
            .readiness header b{font-size:11px;letter-spacing:1.6px;color:#99e6d9}
            .readiness h2{margin:6px 0;font-size:24px;line-height:1.25}
            .readiness header p{margin:0;color:#e0eaf0}
            .readiness .results{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,210px),1fr));
              background:#dbe5ed;gap:1px;border-bottom:1px solid #dbe5ed}
            .readiness .results div{padding:18px 24px;background:#f4f8fb;color:#425a70;font-size:14px}
            .readiness strong{display:block;font-size:26px;color:#102e46}
            .readiness h3{margin:20px 24px 4px;font-size:19px}
            .readiness ol{list-style:none;margin:0 24px 12px;padding:0;counter-reset:step}
            .readiness li{display:grid;grid-template-columns:28px 145px 1fr;gap:12px;padding:14px 0;
              border-bottom:1px solid #dbe5ed;break-inside:avoid}
            .readiness li:before{counter-increment:step;content:counter(step);text-align:center;
              background:#dcf4f0;color:#075c53;border-radius:50%;line-height:26px;height:26px;font-weight:bold}
            .readiness details{padding:8px 24px 20px;color:#435b70;font-size:14px}
            .readiness summary{font-weight:bold;color:#155682;cursor:pointer}
            @media(max-width:680px){body{margin:12px;overflow-wrap:anywhere}.readiness li{grid-template-columns:28px 1fr}
              .readiness li span{grid-column:2}table{display:block;overflow-x:auto}}
            @media print{.readiness header,.readiness header p,.readiness header b{color:#102e46}}
            </style>
            """;

    private static boolean belongsToCurrentRun(Path file) {
        try { return RunIdentity.matches(Files.readString(file, StandardCharsets.UTF_8)); }
        catch (IOException error) { return false; }
    }

    private static long modified(Path path) {
        try { return Files.getLastModifiedTime(path).toMillis(); }
        catch (IOException error) { return Long.MIN_VALUE; }
    }

    private static String unavailable() {
        return "<section class='card'><h2>Controlled benchmark decision summary</h2>"
                + "<p>No readable matching benchmark summary is available for this run and code revision. Run the stakeholder profile "
                + "to include its results. No benchmark metrics have been inferred.</p></section>";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}

