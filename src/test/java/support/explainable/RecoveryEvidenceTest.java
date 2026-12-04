package support.explainable;

import java.util.List;
import org.testng.Assert;
import org.testng.annotations.Test;

public class RecoveryEvidenceTest {
    @Test
    public void availabilityDoesNotCountAsBusinessSuccess() {
        var agent = new SelfHealingLocatorAgent();
        var original = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.CSS, ".old");
        var replacement = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.ID, "cart");
        var candidates = List.of(new SelfHealingLocatorAgent.Candidate(replacement, .9, List.of("stable attribute")));
        var selected = agent.recover("Cart", original, "Missing", candidates,
                locator -> new SelfHealingLocatorAgent.ProbeResult(true, true, "Available"));
        Assert.assertEquals(selected.validationRuns(), 0);
        Assert.assertFalse(selected.promotedForFutureRuns());
        var failed = agent.verifyOutcome(selected, false);
        Assert.assertEquals(failed.validationRuns(), 1);
        Assert.assertEquals(failed.successfulRuns(), 0);
        Assert.assertFalse(failed.promotedForFutureRuns());
        Assert.expectThrows(IllegalStateException.class, () -> agent.verifyOutcome(selected, true));
    }

    @Test
    public void unusableCandidatesNeverBecomeRecoveries() {
        var agent = new SelfHealingLocatorAgent();
        var locator = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.ID, "cart");
        var decision = agent.recover("Cart", locator, "Missing",
                List.of(new SelfHealingLocatorAgent.Candidate(locator, .9, List.of())),
                ignored -> new SelfHealingLocatorAgent.ProbeResult(false, true, "Hidden"));
        Assert.assertFalse(decision.appliedThisRun());
        Assert.assertEquals(decision.validationRuns(), 0);
    }

    @Test
    public void failedVerificationRestartsApprovalEvidence() {
        var agent = new SelfHealingLocatorAgent();
        var original = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.CSS, ".old");
        var replacement = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.ID, "cart");
        var candidates = List.of(new SelfHealingLocatorAgent.Candidate(replacement, .9, List.of("identity")));
        for (int run = 0; run < 3; run++) {
            var selected = agent.recover("Cart", original, "Missing", candidates,
                    ignored -> new SelfHealingLocatorAgent.ProbeResult(true, true, "Available"));
            Assert.assertEquals(agent.verifyOutcome(selected, true).promotedForFutureRuns(), run == 2);
        }
        var broken = agent.recover("Cart", original, "Changed action", candidates,
                ignored -> new SelfHealingLocatorAgent.ProbeResult(true, true, "Available"));
        Assert.assertFalse(agent.verifyOutcome(broken, false).promotedForFutureRuns());
        var retry = agent.recover("Cart", original, "Recheck", candidates,
                ignored -> new SelfHealingLocatorAgent.ProbeResult(true, true, "Available"));
        Assert.assertEquals(retry.validationRuns(), 0);
        Assert.assertFalse(agent.verifyOutcome(retry, true).promotedForFutureRuns());
    }

    @Test
    public void reusedLocatorRetainsDecisionAndIsWithdrawnAfterFailure() {
        var agent = new SelfHealingLocatorAgent();
        var old = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.ID, "old");
        var replacement = new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.ID, "cart");
        var candidates = List.of(new SelfHealingLocatorAgent.Candidate(replacement, .9, List.of("identity")));
        for (int n = 0; n < 3; n++) {
            agent.verifyOutcome(agent.recover("Cart", old, "Missing", candidates,
                    ignored -> new SelfHealingLocatorAgent.ProbeResult(true, true, "Available")), true);
        }
        java.util.List<String> lookups = new java.util.ArrayList<>();
        var element = (org.openqa.selenium.WebElement) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{org.openqa.selenium.WebElement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isDisplayed", "isEnabled" -> true;
                    default -> null;
                });
        var driver = (org.openqa.selenium.WebDriver) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{org.openqa.selenium.WebDriver.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("findElements")) {
                        lookups.add(args[0].toString());
                        return List.of(element);
                    }
                    return null;
                });
        var reused = agent.findWithApprovedRecovery(driver, "Cart", old, candidates);
        Assert.assertNotNull(reused.decision(), "Reused repairs still need business verification");
        agent.verifyOutcome(reused.decision(), false);
        agent.findWithApprovedRecovery(driver, "Cart", old, candidates);
        Assert.assertTrue(lookups.get(0).contains("cart"));
        Assert.assertTrue(lookups.get(1).contains("old"), "Failed override must be withdrawn");
    }
}
