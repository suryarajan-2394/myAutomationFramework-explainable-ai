package support.explainable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.openqa.selenium.By;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.NoSuchElementException;
import org.openqa.selenium.chrome.ChromeDriver;
import org.openqa.selenium.chrome.ChromeOptions;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;
import util.utility;

/** Controlled characterization: test success means the labelled outcome matched, not that every journey succeeded. */
public class LocatorBenchmarkTest {
    private record Result(String scenario, String mode, String outcome, String reason, long millis, String screenshot, boolean applied, boolean expectedMatched) { }
    private final List<Result> results = new ArrayList<>();

    @DataProvider(name = "cases")
    public Object[][] cases() {
        List<Object[]> cases = new ArrayList<>();
        for (var scenario : BenchmarkScenarios.ALL) {
            for (boolean healing : List.of(false, true)) cases.add(new Object[]{scenario.file(), healing});
        }
        return cases.toArray(Object[][]::new);
    }

    @Test(dataProvider = "cases")
    public void benchmark(String fixture, boolean healing) {
        ChromeOptions options = new ChromeOptions();
            String browserBinary = System.getProperty("framework.browser.binary");
            if (browserBinary != null && !browserBinary.isBlank()) options.setBinary(browserBinary);
        options.addArguments("--headless=new", "--window-size=1200,800");
        WebDriver driver = null;
        String outcome = "EXECUTION ERROR", reason = "", screenshot = "";
        boolean applied = false, expectedMatched = false;
        long started = System.nanoTime();
        SelfHealingLocatorAgent agent = new SelfHealingLocatorAgent();
        SelfHealingLocatorAgent.HealingDecision decision = null;
        try {
            driver = new ChromeDriver(options);
            driver.get(Path.of("src/test/resources/locator-fixture", fixture).toAbsolutePath().toUri().toString());
            org.openqa.selenium.WebElement target = null;
            try {
                if (healing) {
                    final WebDriver currentDriver = driver;
                    var resolved = agent.findWithApprovedRecovery(driver, "Shopping cart",
                            new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.CSS, "a.shopping_cart_link"),
                            List.of(new SelfHealingLocatorAgent.Candidate(
                                    new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.DATA_TEST, "shopping-cart-link"),
                                    .9, List.of("reviewed stable attribute"))),
                            element -> CartRecoveryPolicy.accepts(element, currentDriver.getCurrentUrl()));
                    decision = resolved.decision();
                    applied = decision != null && decision.appliedThisRun(); // Count before click/verification can fail.
                    target = resolved.element();
                } else target = driver.findElement(By.cssSelector("a.shopping_cart_link"));
            } catch (NoSuchElementException unavailable) {
                outcome = "BLOCKED SAFELY";
                reason = unavailable.getMessage();
                if (unavailable instanceof SelfHealingLocatorAgent.RecoveryRejectedException rejected)
                    reason += " Candidate evidence: " + rejected.decision().candidates();
            }
            if (target != null) {
                target.click();
                boolean correct = driver.getCurrentUrl().endsWith("/cart.html")
                        && driver.findElements(By.tagName("h1")).stream().anyMatch(e -> e.getText().equals("Cart fixture"));
                if (decision != null) {
                    decision = agent.verifyOutcome(decision, correct);
                    reason = decision.businessUpdate() + " Candidate evidence: " + decision.candidates()
                            + ". Rule scores are not calibrated probabilities.";
                }
                outcome = correct ? (applied ? "VERIFIED RECOVERY" : "ORIGINAL WORKED")
                        : applied ? "FALSE HEAL" : "BASELINE FAILED";
            }
            String expected = healing ? BenchmarkScenarios.find(fixture).guardedOutcome()
                    : fixture.equals("original.html") ? "ORIGINAL WORKED" : "BLOCKED SAFELY";
            expectedMatched = outcome.equals(expected);
            Assert.assertEquals(outcome, expected, "Unexpected benchmark outcome for " + fixture);
        } catch (org.openqa.selenium.WebDriverException error) {
            outcome = "EXECUTION ERROR";
            reason = error.getClass().getSimpleName() + ": " + error.getMessage();
            throw error;
        } finally {
            if (driver != null) {
                try { screenshot = ((TakesScreenshot) driver).getScreenshotAs(OutputType.BASE64); }
                catch (org.openqa.selenium.WebDriverException evidenceError) { reason += " Screenshot unavailable: " + evidenceError.getClass().getSimpleName(); }
            }
            results.add(new Result(fixture, healing ? "Guarded recovery" : "Selenium baseline", outcome,
                    reason, (System.nanoTime() - started) / 1_000_000, screenshot, applied, expectedMatched));
            if (driver != null) driver.quit();
        }
    }

    private static String outcomeMeaning(String outcome) {
        return switch (outcome) {
            case "ORIGINAL WORKED" -> "The original locator worked; no repair was needed.";
            case "VERIFIED RECOVERY" -> "The replacement opened the expected cart page.";
            case "FALSE HEAL" -> "The replacement was clicked, but opened the wrong result. It must not be approved.";
            case "BLOCKED SAFELY" -> "No replacement was clicked. Check eligibility: a recoverable case is a missed recovery.";
            default -> "The result could not be verified. Inspect technical evidence.";
        };
    }

    @AfterClass(alwaysRun = true)
    public void writeHtml() throws Exception {
        var metrics = BenchmarkMetrics.summarize(results.stream().map(r ->
                new BenchmarkMetrics.Attempt(r.mode.equals("Guarded recovery"), r.applied, r.outcome, BenchmarkScenarios.find(r.scenario).recoverable())).toList());
        long healed = metrics.correct(), falseHeals = metrics.falseHeals(), applied = metrics.applied();
        String precision = metrics.precision();
        boolean complete = results.size() == cases().length && results.stream().allMatch(r -> r.expectedMatched);
        StringBuilder html = new StringBuilder("""
                <!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Shopping cart resilience benchmark</title><style>
                body{font:17px system-ui;background:#f1f5f9;color:#183047;margin:0}main{max-width:1000px;margin:auto;padding:32px}
                article,header{background:white;padding:24px;margin:18px 0;border-radius:14px}h1{font-size:32px}summary{cursor:pointer}
                img{max-width:100%;border:1px solid #ddd}small{color:#52657a}.alert{border-left:6px solid #c65d00}b{color:#154c79}
                </style><main><header><h1>Can the shopping cart recover safely?</h1>
                <p>A controlled comparison of ordinary Selenium and reviewed replacement locators.</p>
                <p>Verified recovery means the expected cart page opened. Finding a clickable element alone is insufficient.</p></header>
                """);
        html.append("<article class='alert'" + RunIdentity.attributes() + "><h2>Decision summary</h2><p>").append(healed)
                .append(" verified recoveries; ").append(falseHeals).append(" incorrect recoveries; verified recovery rate ")
                .append(precision).append("</p><p>Conservative verified-recovery rate = correct recoveries divided by all applied replacements, including unverified execution failures. ")
                .append("The wrong-target case tests the cart destination guard. Automatic reuse still requires business-outcome verification.</p>")
                .append("<small>This is a small synthetic benchmark, not evidence of production accuracy. A passing test suite means labelled outcomes were reproduced.</small></article>");
        html.insert(html.indexOf("</article>"), "<div data-benchmark-metrics='1' data-correct='" + healed
                + "' data-false='" + falseHeals + "' data-total='" + results.size() + "' data-applied='" + applied
                + "' data-unverified='" + metrics.unverified() + "' data-errors='" + metrics.errors() + "'></div>");
        html.insert(html.indexOf("</article>"), RunIdentity.card() + "<p><b>Benchmark completeness:</b> "
                + (complete ? "All expected scenarios reproduced (including known unsafe outcomes; not all repairs were correct)" : "INCOMPLETE OR FAILED: do not approve readiness")
                + "; " + results.size() + "/" + cases().length + " executions recorded. Unverified applied repairs: " + metrics.unverified()
                + "; execution errors: " + metrics.errors() + "; guarded abstentions: " + metrics.blocked()
                + "; false-heal rate (all applied attempts): " + (applied == 0 ? "Not measured" : String.format(java.util.Locale.ROOT, "%.1f%%", 100.0 * falseHeals / applied)) + "</p>");
        html.insert(html.indexOf("</article>"), "<div data-eligible='" + metrics.eligible() + "' data-recovered='" + metrics.eligibleRecovered()
                + "' data-missed='" + metrics.missed() + "'></div><p><b>Recovery coverage:</b> " + metrics.coverage()
                + " (" + metrics.eligibleRecovered() + "/" + metrics.eligible() + " eligible failures recovered); missed: " + metrics.missed() + "</p>"
                + ScenarioSuggestions.html(metrics));
        String advice = !complete || metrics.errors() > 0 || metrics.unverified() > 0
                ? "Evidence is incomplete or failed. Investigate execution errors and unverified repairs before any readiness decision."
                : falseHeals > 0
                ? "Keep automatic reuse restricted. A replacement opened the wrong page; check its destination and role before clicking, then verify the expected page."
                : applied == 0 ? "Recovery accuracy is not measured: no replacements were applied. Add recoverable changes before assessing readiness."
                : "No incorrect recovery was observed in these cases. This small sample does not establish production safety; broaden the benchmark before rollout.";
        String guidance = "<h2>Proposed acceptance targets</h2><p>At least 95% correct recovery precision, zero observed incorrect recoveries, and correct behavior on every safety fixture. Expand to at least 100 independently designed mutations before broader rollout. These are proposed project targets, not an industry standard.</p><h2>What should we do next?</h2><p><b>Stakeholder decision:</b> " + advice + "</p>"
                + "<p><b>Tech lead priority:</b> Cart destination and role checks are now implemented. Keep the duplicate, hidden and disabled checks; retain existing misleading-link and script-redirect cases; extend them with delegated JavaScript handlers and stale-element cases. "
                + "Retest the wrong-destination case: it should be rejected before clicking while the changed-class case should still recover.</p>"
                + "<p><b>Architect priority:</b> Keep candidate selection, safety rules and business verification separate. "
                + "Record why each candidate was accepted or rejected. Reuse only replacements backed by verified business outcomes.</p>"
                + "<p><b>Research improvement:</b> Add more independent mutations and repeat runs. Measure correct recovery, false healing, "
                + "blocked recoverable cases and time. Do not raise precision by simply rejecting every candidate; safe useful recovery is the goal.</p>"
                + "<p>These are rule-based recommendations from observed benchmark outcomes, not model-generated explanations. "
                + "Destination and role guards are implemented; broader cases and architecture work are proposed. No future score is guaranteed.</p>";
        int endSummary = html.indexOf("</article>");
        html.insert(endSummary, guidance);
        for (Result r : results) {
            html.append("<article><h2>").append(escape(r.scenario.replace(".html", "").replace("-", " "))).append(" · ").append(escape(r.mode))
                    .append("</h2><p>Ground truth: ").append(BenchmarkScenarios.find(r.scenario).recoverable() ? "Recoverable original-locator failure" : "Original unchanged or unsafe/unavailable replacement")
                    .append("</p><p><b>").append(escape(r.outcome)).append("</b></p><p>").append(outcomeMeaning(r.outcome)).append("</p><details><summary>Technical evidence</summary><pre style='white-space:pre-wrap;overflow-wrap:anywhere'>").append(escape(r.reason)).append("</pre></details><p>")
                    .append("</p><small>Elapsed ").append(r.millis).append(" ms (navigation, lookup, action, verification and screenshot; includes browser startup).</small>");
            if (!r.screenshot.isEmpty()) html.append("<details><summary>See the browser evidence</summary><img alt='Final browser state' src='data:image/png;base64,").append(r.screenshot).append("'></details>");
            html.append("</article>");
        }
        html.append("</main></html>");
        Path destination = Path.of("AutomationReports", "benchmark", "locator-benchmark-" + utility.timeStamp() + ".html");
        Files.createDirectories(destination.getParent());
        Files.writeString(destination, html, StandardCharsets.UTF_8);
        System.out.println("Open benchmark report: " + destination.toAbsolutePath());
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
