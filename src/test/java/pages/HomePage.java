package pages;

import java.time.Duration;
import java.util.List;

import org.openqa.selenium.By;
import org.openqa.selenium.WebDriver;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.FindBy;
import support.explainable.ExplainableAiAgent;
import support.explainable.ExplainableAiIntegration;
import support.explainable.SelfHealingLocatorAgent;

public class HomePage extends BasePageClass{
    private static final SelfHealingLocatorAgent.Context OPEN_CART =
            new SelfHealingLocatorAgent.Context("Inventory", "Open cart");
	private static final SelfHealingLocatorAgent.Locator CART_ORIGINAL =
			new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.CSS, "a.shopping_cart_link");
	private static final SelfHealingLocatorAgent.Locator CART_APPROVED =
			new SelfHealingLocatorAgent.Locator(SelfHealingLocatorAgent.Strategy.CSS, "a[data-test='shopping-cart-link']");
	private SelfHealingLocatorAgent.HealingDecision pendingCartDecision;
    private String cartRepairSource;
	private final SelfHealingLocatorAgent cartRecovery = new SelfHealingLocatorAgent();

	public HomePage(WebDriver driver) {
		super(driver);
	}
	
	@FindBy(xpath = "//a[@class='shopping_cart_link']")
	WebElement cartIcon;
	
	@FindBy(id = "react-burger-menu-btn")
	WebElement hamburgerMenuButton;
	
	@FindBy(xpath = "//a[text()='Logout']")
	WebElement logOutButton;
	
    public void selectProduct(String productName) {
        new org.openqa.selenium.support.ui.WebDriverWait(driver, Duration.ofSeconds(10))
                .until(d -> !d.findElements(By.cssSelector(".inventory_item")).isEmpty());
        ProductSelection.select(driver, productName);
    }

	public void clickOnCart() {
		pendingCartDecision = null;
		if (Boolean.getBoolean("framework.healing.cart.enabled")) {
			cartRepairSource = StackWalker.getInstance().walk(frames -> frames
                    .filter(f -> f.getClassName().equals(HomePage.class.getName()))
                    .map(f -> "src/test/java/pages/" + f.getFileName() + ":" + f.getLineNumber())
                    .findFirst().orElse("src/test/java/pages/HomePage.java (line unavailable)"));
            SelfHealingLocatorAgent.ResolvedElement resolved;
            try {
                resolved = cartRecovery.findWithApprovedRecovery(
					driver, OPEN_CART, "Cart link", CART_ORIGINAL,
					List.of(new SelfHealingLocatorAgent.Candidate(CART_APPROVED, 0.90,
							List.of("reviewed-data-test", "cart-link-role"))),
                        element -> support.explainable.CartRecoveryPolicy.accepts(element, driver.getCurrentUrl()),
                        detail -> ExplainableAiIntegration.repairEvent("Saved repair withdrawn", detail, cartRepairSource));
            } catch (SelfHealingLocatorAgent.RecoveryRejectedException rejected) {
                ExplainableAiIntegration.candidateEvidence(rejected.decision());
                ExplainableAiIntegration.repairEvent("Automatic repair blocked", rejected.getMessage(), cartRepairSource);
                throw rejected;
            } catch (org.openqa.selenium.NoSuchElementException rejected) {
                ExplainableAiIntegration.repairEvent("Attempt 1 failed; automatic repair blocked",
                        rejected.getMessage(), cartRepairSource);
                throw rejected;
            }
			pendingCartDecision = resolved.decision();
			if (resolved.decision() != null) {
                ExplainableAiIntegration.candidateEvidence(resolved.decision());
                if (resolved.decision().reused()) {
                    ExplainableAiIntegration.repairEvent("Saved repair rechecked",
                            OPEN_CART.label() + ": " + resolved.decision().replacementLocator().display()
                            + " passed live safety checks. Original not tried. Cart contents still need verification.", cartRepairSource);
                } else {
                    ExplainableAiIntegration.repairEvent("Attempt 1: original locator failed",
                        OPEN_CART.label() + ": " + resolved.decision().failureReason(), cartRepairSource);
                    ExplainableAiIntegration.repairEvent("Automatic runtime repair selected",
                            resolved.decision().failedLocator().display() + " -> " + resolved.decision().replacementLocator().display()
                            + ". Replacement passed uniqueness, availability and cart-control safety checks. "
                            + "No Java source line was rewritten. The next click is attempt 2 at this step.", cartRepairSource);
                }
				ExplainableAiIntegration.record("Cart locator recovery", "Unique, visible and enabled cart link",
						"Candidate selected (navigation still requires verification): "
								+ resolved.decision().failedLocator().display() + " -> "
								+ resolved.decision().replacementLocator().display(),
						ExplainableAiAgent.Outcome.PASS, 0);
			}
			resolved.element().click();
		} else {
			cartIcon.click();
		}
		driver.manage().timeouts().implicitlyWait(Duration.ofSeconds(5));
	}
	
    /** Call once, immediately after checking the cart navigation postcondition. */
    public void recordCartOutcome(boolean succeeded) {
        if (pendingCartDecision == null) return;
        var verified = cartRecovery.verifyOutcome(pendingCartDecision, succeeded);
        pendingCartDecision = null;
        String stage = verified.reused()
                ? (succeeded ? "Saved repair verified" : "Saved repair withdrawn after failed verification")
                : (succeeded ? "Attempt 2: passed after healing" : "Attempt 2: failed after healing");
        ExplainableAiIntegration.repairEvent(stage,
                verified.businessUpdate() + " Business verification covers the complete cart contents; this is not a second complete test run.", cartRepairSource);
        ExplainableAiIntegration.record("Verify cart recovery", "Correct cart page, product, quantity and no additional items verified",
                verified.businessUpdate() + " " + verified.successRateLabel(),
                succeeded ? ExplainableAiAgent.Outcome.PASS : ExplainableAiAgent.Outcome.FAIL, 0);
    }

	public void logOutFromApplication() {
		hamburgerMenuButton.click();
		logOutButton.click();
	}
	
	

}
