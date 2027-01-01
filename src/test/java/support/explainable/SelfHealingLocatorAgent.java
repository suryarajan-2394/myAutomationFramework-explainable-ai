package support.explainable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.openqa.selenium.By;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;

/**
 * Guarded self-healing for Selenium locators.
 * A replacement is used only after a live visibility/enabled check and a rule-score threshold.
 * It is promoted to an in-memory override only after repeated successful validations.
 */
public final class SelfHealingLocatorAgent {
    public enum Strategy { CSS, ID, NAME, XPATH, DATA_TEST }

    public record Locator(Strategy strategy, String value) {
        public Locator {
            Objects.requireNonNull(strategy, "strategy");
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Locator value is required.");
        }
        public String display() { return strategy + ": " + value; }
    }

    public record Candidate(Locator locator, double baseConfidence, List<String> matchingSignals) {
        public Candidate {
            if (!Double.isFinite(baseConfidence) || baseConfidence < 0 || baseConfidence > 1) throw new IllegalArgumentException("Confidence must be between 0 and 1.");
            matchingSignals = matchingSignals == null ? List.of() : List.copyOf(matchingSignals);
        }
    }

    public record ProbeResult(boolean visible, boolean enabled, String observed) {
        public boolean usable() { return visible && enabled; }
    }

    public record Context(String page, String action) {
        public Context {
            if (page == null || page.isBlank() || action == null || action.isBlank())
                throw new IllegalArgumentException("Page and action are required.");
        }
        public String label() { return page + " / " + action; }
    }

    private static final Context DEFAULT = new Context("Legacy", "Unspecified");
    private record Target(Context context, String elementName, Locator original) {}
    private record EvidenceKey(Target target, Locator replacement) {}

    public record HealingDecision(Context context, boolean reused, String elementName, Locator failedLocator, Locator replacementLocator,
                                  String failureReason, double matchConfidence, int successfulRuns,
                                  int validationRuns, double replacementSuccessRate, boolean appliedThisRun,
                                  boolean promotedForFutureRuns, String businessUpdate, List<CandidateAudit> candidates) {
        public HealingDecision { candidates = List.copyOf(candidates); }
        public String successRateLabel() {
            return validationRuns == 0 ? "Not yet measured" : String.format(Locale.ROOT, "%.1f%% (%d/%d validated runs)",
                    replacementSuccessRate * 100, successfulRuns, validationRuns);
        }
    }

    public record CandidateAudit(Locator locator, double score, List<String> signals, String disposition, String observation) {
        public CandidateAudit { signals = List.copyOf(signals); }
    }
    public static final class RecoveryRejectedException extends NoSuchElementException {
        private final HealingDecision decision;
        RecoveryRejectedException(HealingDecision decision, Throwable cause) {
            super(decision.failureReason() + "; no safe reviewed replacement; no click performed", cause);
            this.decision = decision;
        }
        public HealingDecision decision() { return decision; }
    }

    public record ResolvedElement(WebElement element, HealingDecision decision) { }
    @FunctionalInterface public interface LocatorProbe { ProbeResult inspect(Locator locator); }

    private static final class Reliability {
        private int successfulRuns;
        private int validationRuns;
        void record(boolean success) { validationRuns++; if (success) successfulRuns++; }
        double rate() { return validationRuns == 0 ? 0 : (double) successfulRuns / validationRuns; }
    }

    private final double confidenceThreshold;
    private final int promotionMinimumRuns;
    private final double promotionSuccessThreshold;
    private final java.util.Set<HealingDecision> verifiedDecisions = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Map<EvidenceKey, Reliability> evidence = new HashMap<>();
    private final Map<Target, Locator> promotedOverrides = new HashMap<>();

    public SelfHealingLocatorAgent() { this(0.80, 3, 0.85); }

    public SelfHealingLocatorAgent(double confidenceThreshold, int promotionMinimumRuns, double promotionSuccessThreshold) {
        this.confidenceThreshold = confidenceThreshold;
        this.promotionMinimumRuns = promotionMinimumRuns;
        this.promotionSuccessThreshold = promotionSuccessThreshold;
    }

    /** Use this to retain actual historic outcomes from prior CI/test runs. */
    public void recordHistoricalOutcome(String elementName, Locator original, Locator locator, boolean success) {
        reliability(new Target(DEFAULT, elementName, original), locator).record(success);
    }

    /**
     * Selects and validates a replacement. The returned decision is an audit record and should be
     * written to the Explainable AI/Extent report.
     */
    public HealingDecision recover(String elementName, Locator failedLocator, String failureReason,
                                   List<Candidate> candidates, LocatorProbe probe) {
        return recover(DEFAULT, elementName, failedLocator, failureReason, candidates, probe);
    }

    public HealingDecision recover(Context context, String elementName, Locator failedLocator, String failureReason,
                                   List<Candidate> candidates, LocatorProbe probe) {
        Target target = new Target(Objects.requireNonNull(context), elementName, failedLocator);
        Candidate winner = null;
        List<CandidateAudit> audits = new ArrayList<>();
        for (Candidate candidate : candidates.stream().sorted(Comparator.comparingDouble(this::scoreCandidate).reversed()).toList()) {
            double score = scoreCandidate(candidate);
            if (score < confidenceThreshold) {
                audits.add(new CandidateAudit(candidate.locator(), score, candidate.matchingSignals(), "REJECTED", "Below rule-score threshold " + confidenceThreshold));
                continue;
            }
            if (winner != null) {
                audits.add(new CandidateAudit(candidate.locator(), score, candidate.matchingSignals(), "NOT PROBED", "A higher-ranked safe candidate was already selected"));
                continue;
            }
            ProbeResult observed = probe.inspect(candidate.locator());
            audits.add(new CandidateAudit(candidate.locator(), score, candidate.matchingSignals(),
                    observed.usable() ? "SELECTED" : "REJECTED", observed.observed()));
            if (observed.usable()) winner = candidate;
        }

        if (winner == null) {
            return new HealingDecision(context, false, elementName, failedLocator, null, failureReason, 0, 0, 0, 0,
                    false, false, "The journey remains blocked because no safe replacement element was confirmed.", audits);
        }

        double score = scoreCandidate(winner);
        Reliability reliability = reliability(target, winner.locator());
        // A usable element is not evidence that the business action succeeded.
        boolean promoted = false; // Promotion requires an explicit verified business outcome.

        return new HealingDecision(context, false, elementName, failedLocator, winner.locator(), failureReason, score,
                reliability.successfulRuns, reliability.validationRuns, reliability.rate(), true, promoted,
                "A replacement was selected. The business outcome still needs verification.", audits);
    }

    /** Record only after the caller has checked the intended business postcondition. */
    public HealingDecision verifyOutcome(HealingDecision decision, boolean succeeded) {
        if (decision == null || !decision.appliedThisRun()) return decision;
        if (!verifiedDecisions.add(decision)) throw new IllegalStateException("Decision already verified.");
        Target target = new Target(decision.context(), decision.elementName(), decision.failedLocator());
        Reliability history = reliability(target, decision.replacementLocator());
        history.record(succeeded);
        boolean promoted = succeeded && history.validationRuns >= promotionMinimumRuns
                && history.rate() >= promotionSuccessThreshold;
        if (!succeeded) withdraw(target, decision.replacementLocator());
        if (promoted) promotedOverrides.put(target, decision.replacementLocator());
        HealingDecision verified = new HealingDecision(decision.context(), decision.reused(),
                decision.elementName(), decision.failedLocator(), decision.replacementLocator(),
                decision.failureReason(), decision.matchConfidence(), history.successfulRuns, history.validationRuns,
                history.rate(), true, promoted, succeeded
                ? "The expected business outcome was verified after using the replacement."
                : "The replacement was usable, but the expected business outcome failed. Approval evidence cleared for this action.", decision.candidates());
        verifiedDecisions.add(verified);
        return verified;
    }

    /**
     * Selenium entry point. The recovered element is used in this run. Its decision can be passed to
     * ExplainableAiIntegration/Extent reporting. An exception is rethrown when there is no safe candidate.
     */
    public ResolvedElement findWithRecovery(WebDriver driver, String elementName, Locator original,
                                             List<Candidate> candidates) {
        return findWithRecovery(driver, DEFAULT, elementName, original, candidates, true, element -> true);
    }

    /** Restrict recovery to reviewed candidates when discovery would be unsafe for this action. */
    public ResolvedElement findWithApprovedRecovery(WebDriver driver, String elementName, Locator original,
                                                     List<Candidate> candidates) {
        return findWithRecovery(driver, DEFAULT, elementName, original, candidates, false, element -> true);
    }

    public ResolvedElement findWithApprovedRecovery(WebDriver driver, String elementName, Locator original,
            List<Candidate> candidates, java.util.function.Predicate<WebElement> safetyRule) {
        return findWithRecovery(driver, DEFAULT, elementName, original, candidates, false, safetyRule);
    }

    public ResolvedElement findWithApprovedRecovery(WebDriver driver, Context context, String elementName,
            Locator original, List<Candidate> candidates, java.util.function.Predicate<WebElement> safetyRule,
            java.util.function.Consumer<String> onWithdrawal) {
        return resolve(driver, context, elementName, original, candidates, false, safetyRule, onWithdrawal);
    }

    private ResolvedElement findWithRecovery(WebDriver driver, Context context, String elementName, Locator original,
                                             List<Candidate> candidates, boolean discover, java.util.function.Predicate<WebElement> safetyRule) {
        return resolve(driver, context, elementName, original, candidates, discover, safetyRule, ignored -> {});
    }

    private ResolvedElement resolve(WebDriver driver, Context context, String elementName, Locator original,
            List<Candidate> candidates, boolean discover, java.util.function.Predicate<WebElement> safetyRule,
            java.util.function.Consumer<String> onWithdrawal) {
        Target target = new Target(Objects.requireNonNull(context), elementName, original);
        Locator saved = promotedOverrides.get(target);
        if (saved != null) {
            Candidate approved = candidates.stream().filter(c -> saved.equals(c.locator())
                    && scoreCandidate(c) >= confidenceThreshold).findFirst().orElse(null);
            String reason = "No longer approved at the current rule threshold";
            if (approved != null) {
                List<WebElement> matches = driver.findElements(toBy(saved));
                reason = "Expected one match, found " + matches.size();
                if (matches.size() == 1) {
                    WebElement match = matches.get(0);
                    reason = "Visibility, enabled state or action safety check failed";
                    if (match.isDisplayed() && match.isEnabled() && safetyRule.test(match)) {
                        Reliability history = reliability(target, saved);
                        double score = scoreCandidate(approved);
                        var audit = new CandidateAudit(saved, score, approved.matchingSignals(), "SELECTED",
                                "Previously verified; live safety checks passed again");
                        return new ResolvedElement(match, new HealingDecision(context, true, elementName, original, saved,
                                "Reused a verified replacement; original not tried.", score, history.successfulRuns,
                                history.validationRuns, history.rate(), true, true,
                                "Reused replacement still requires business verification.", List.of(audit)));
                    }
                }
            }
            withdraw(target, saved);
            onWithdrawal.accept(context.label() + ": " + saved.display() + ". " + reason + ". Trying the original.");
        }
        try {
            List<WebElement> originals = driver.findElements(toBy(original));
            if (originals.size() != 1) throw new NoSuchElementException("Original locator is missing or ambiguous.");
            WebElement element = originals.get(0);
            if (element.isDisplayed() && element.isEnabled() && safetyRule.test(element)) {
                return new ResolvedElement(element, null);
            }
            throw new NoSuchElementException("Original locator matched a control rejected by visibility, enabled-state or cart safety checks: " + original.display()
                    + "; tag=" + element.getTagName() + "; role=" + element.getAttribute("role") + "; href=" + element.getAttribute("href"));
        } catch (NoSuchElementException failure) {
            LocatorProbe seleniumProbe = locator -> {
                List<WebElement> matches = driver.findElements(toBy(locator));
                if (matches.size() != 1) return new ProbeResult(false, false,
                        "Candidate must resolve to exactly one element; found " + matches.size());
                for (WebElement match : matches) {
                    try {
                        if (!match.isDisplayed()) return new ProbeResult(false, match.isEnabled(), "Rejected: hidden control");
                        if (!match.isEnabled()) return new ProbeResult(true, false, "Rejected: disabled control");
                        if (!safetyRule.test(match)) return new ProbeResult(false, false, "Rejected: destination or role safety rule");
                        return new ProbeResult(true, true, "Unique, visible, enabled; action-specific safety rule passed");
                    } catch (WebDriverException error) {
                        return new ProbeResult(false, false, "Probe error: " + error.getClass().getSimpleName());
                    }
                }
                return new ProbeResult(false, false, "Candidate not visible/enabled on the current page.");
            };
            List<Candidate> allCandidates = new ArrayList<>(candidates);
            if (discover) allCandidates.addAll(discoverCandidates(driver, elementName));
            allCandidates.removeIf(candidate -> candidate.locator().equals(saved));
            HealingDecision decision = recover(context, elementName, original, rootMessage(failure), allCandidates, seleniumProbe);
            if (!decision.appliedThisRun()) throw new RecoveryRejectedException(decision, failure);
            List<WebElement> replacements = driver.findElements(toBy(decision.replacementLocator()));
            if (replacements.size() != 1 || !replacements.get(0).isDisplayed()
                    || !replacements.get(0).isEnabled() || !safetyRule.test(replacements.get(0)))
                throw new NoSuchElementException("Replacement changed or failed the safety rule before use.");
            return new ResolvedElement(replacements.get(0), decision);
        }
    }


    /**
     * Bounded discovery: scans standard interactive controls and proposes only candidates whose
     * stable attributes semantically overlap with the logical element name. Every proposal still
     * must pass the live visible/enabled validation in recover().
     */
    public List<Candidate> discoverCandidates(WebDriver driver, String elementName) {
        List<Candidate> discovered = new ArrayList<>();
        List<String> targetTokens = tokens(elementName);
        for (WebElement element : driver.findElements(By.cssSelector("input,textarea,select,button,a"))) {
            try {
                String id = element.getAttribute("id");
                String dataTest = element.getAttribute("data-test");
                String name = element.getAttribute("name");
                String aria = element.getAttribute("aria-label");
                String attributes = String.join(" ", nonBlank(id), nonBlank(dataTest), nonBlank(name), nonBlank(aria));
                double overlap = overlap(targetTokens, tokens(attributes));
                if (overlap < 0.50) continue;
                Locator locator = !blank(id) ? new Locator(Strategy.ID, id)
                        : !blank(dataTest) ? new Locator(Strategy.DATA_TEST, dataTest)
                        : !blank(name) ? new Locator(Strategy.NAME, name) : null;
                if (locator == null) continue;
                List<String> signals = new ArrayList<>(List.of("semantic-token-match"));
                if (!blank(id) || !blank(dataTest)) signals.add("stable-attribute");
                if (!blank(aria)) signals.add("accessible-name");
                discovered.add(new Candidate(locator, 0.65 + (0.25 * overlap), signals));
            } catch (WebDriverException ignored) { /* element changed during DOM scan */ }
        }
        return discovered;
    }

    /** Executive-friendly HTML with technical evidence retained below the business summary. */
    public static void writeExecutiveHtml(Path destination, String testName, HealingDecision decision) throws IOException {
        Files.createDirectories(destination.getParent());
        String replacement = decision.replacementLocator() == null ? "No replacement applied" : decision.replacementLocator().display();
        String status = !decision.appliedThisRun() ? "BLOCKED" : decision.validationRuns() == 0 ? "AWAITING VERIFICATION" : "SEE VERIFIED OUTCOMES";
        String content = """
            <!doctype html><html><head><meta charset="utf-8"><title>Test Resilience Executive Brief</title>
            <style>
            body{margin:0;background:#f4f7fb;color:#172033;font:15px Arial,sans-serif}.hero{background:#102a43;color:#fff;padding:34px 9%%}.hero h1{margin:0;font-size:28px}.hero p{color:#cbd5e1;margin:8px 0 0}.wrap{max-width:1180px;margin:28px auto;padding:0 24px}.kpis{display:grid;grid-template-columns:repeat(4,1fr);gap:16px}.kpi,.panel{background:#fff;border-radius:12px;box-shadow:0 2px 8px #cbd5e166;padding:20px}.number{font-size:28px;font-weight:700;margin-bottom:7px}.label{color:#64748b}.good{color:#14804a}.warn{color:#b45309}.bad{color:#b42318}.panel{margin-top:18px}.panel h2{margin:0 0 14px;font-size:19px}.grid{display:grid;grid-template-columns:1fr 1fr;gap:16px}.box{padding:15px;border-radius:8px;background:#f8fafc}.box b{display:block;margin-bottom:6px}.business{border-left:5px solid #2563eb;background:#eff6ff;padding:16px;margin:14px 0}.technical{font-family:Consolas,monospace;font-size:13px;background:#0f172a;color:#e2e8f0;padding:14px;border-radius:7px;overflow:auto}.badge{padding:5px 10px;border-radius:16px;background:#dcfce7;color:#166534;font-weight:bold}.blocked{background:#fee2e2;color:#991b1b}@media(max-width:760px){.kpis,.grid{grid-template-columns:1fr}}</style>
            </head><body><section class="hero"><h1>Test Resilience Executive Brief</h1><p>%s | Automated UI recovery and business impact summary</p></section>
            <main class="wrap"><section class="kpis"><div class="kpi"><div class="number %s">%s</div><div class="label">Test outcome after recovery</div></div><div class="kpi"><div class="number">%s</div><div class="label">Replacement reliability</div></div><div class="kpi"><div class="number">%s</div><div class="label">Rule match score</div></div><div class="kpi"><div class="number">%s</div><div class="label">In-memory reuse status</div></div></section>
            <section class="panel"><h2>Business update</h2><div class="business"><b>%s</b><br>%s</div></section>
            <section class="panel"><h2>What changed automatically</h2><div class="grid"><div class="box"><b>Failed element</b>%s</div><div class="box"><b>Verified replacement</b>%s</div></div></section>
            <section class="panel"><h2>Why the original element failed</h2><p>%s</p><h2>Validation and governance</h2><p>The replacement was used only after it was present, visible, and enabled. It is %s within this agent instance only.</p><div class="technical">Failure evidence: %s\nMatch signals and rule score: %.1f%%\nValidated replacement success: %s</div></section>
            </main></body></html>
            """.formatted(html(testName), decision.appliedThisRun() ? "good" : "bad", status,
                html(decision.successRateLabel()), String.format(Locale.ROOT, "%.1f%%", decision.matchConfidence() * 100),
                decision.promotedForFutureRuns() ? "Promoted" : "Monitoring", html(status), html(decision.businessUpdate()),
                html(decision.failedLocator().display()), html(replacement), html(plainFailureReason(decision.failureReason())),
                decision.promotedForFutureRuns() ? "approved for automatic reuse" : "being monitored before in-memory reuse",
                html(decision.failureReason()), decision.matchConfidence() * 100, html(decision.successRateLabel()));
        Files.writeString(destination, content, StandardCharsets.UTF_8);
    }

    public static List<String> extentLogLines(HealingDecision decision) {
        List<String> lines = new ArrayList<>();
        lines.add("SELF-HEALING: " + (decision.appliedThisRun() ? "Replacement applied" : "No safe replacement"));
        lines.add("BUSINESS UPDATE: " + decision.businessUpdate());
        lines.add("LOCATOR CHANGE: " + decision.failedLocator().display() + " -> "
                + (decision.replacementLocator() == null ? "none" : decision.replacementLocator().display()));
        lines.add("REPLACEMENT SUCCESS: " + decision.successRateLabel());
        return lines;
    }

    private double scoreCandidate(Candidate candidate) {
        double signalBonus = Math.min(0.12, candidate.matchingSignals().stream().distinct().count() * 0.03);
        return Math.min(0.99, candidate.baseConfidence() + signalBonus);
    }
    private void withdraw(Target target, Locator locator) {
        promotedOverrides.remove(target, locator);
        evidence.remove(new EvidenceKey(target, locator));
    }

    private Reliability reliability(Target target, Locator locator) {
        return evidence.computeIfAbsent(new EvidenceKey(target, locator), ignored -> new Reliability());
    }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static String nonBlank(String value) { return blank(value) ? "" : value; }
    private static List<String> tokens(String value) {
        if (blank(value)) return List.of();
        return List.of(value.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")).stream()
                .filter(token -> token.length() > 1)
                .filter(token -> !List.of("field", "button", "input", "checkout", "page").contains(token))
                .distinct().toList();
    }
    private static double overlap(List<String> target, List<String> candidate) {
        if (target.isEmpty()) return 0;
        long matches = target.stream().filter(candidate::contains).count();
        return (double) matches / target.size();
    }
    private static By toBy(Locator locator) {
        return switch (locator.strategy()) {
            case CSS -> By.cssSelector(locator.value());
            case ID -> By.id(locator.value());
            case NAME -> By.name(locator.value());
            case XPATH -> By.xpath(locator.value());
            case DATA_TEST -> By.cssSelector("[data-test='" + locator.value().replace("'", "\\'") + "']");
        };
    }
    private static String rootMessage(Throwable error) { Throwable root = error; while (root.getCause() != null) root = root.getCause(); return root.getClass().getSimpleName() + ": " + root.getMessage(); }
    private static String plainFailureReason(String reason) {
        String lower = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
        if (lower.contains("no such element") || lower.contains("timeout")) return "The page no longer exposed the expected checkout field when the test reached it.";
        return reason == null || reason.isBlank() ? "The original locator did not identify a usable page element." : reason;
    }
    private static String businessUpdate(String elementName, Reliability reliability, boolean promoted) {
        String outcome = "The customer journey continued without a manual test-script change.";
        String governance = promoted ? " The verified replacement is now approved for automatic reuse." : " The replacement is being monitored before automatic reuse.";
        return "The \"" + elementName + "\" control was recovered automatically. " + outcome + governance
                + " Current validated reliability: " + String.format(Locale.ROOT, "%.1f%%", reliability.rate() * 100) + ".";
    }
    private static String html(String value) { return value == null ? "" : value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }
}
