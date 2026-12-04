package testCase;

import org.testng.annotations.Test;
import org.testng.Assert;
import org.openqa.selenium.By;
import org.openqa.selenium.support.ui.WebDriverWait;
import java.time.Duration;

import com.aventstack.extentreports.Status;

public class CartTest extends BaseTest {

	@Test
	public void AddToCartTestCase() throws Throwable {

		driver.get(URL);
		driver.manage().window().maximize();
		driver.navigate().refresh();

		try {

			explainedStep("Log in", "Inventory page is displayed", () -> loginPage.loginFunction(testData.getTestData("3", "userName"), testData.getTestData("3", "password")),
					() -> Assert.assertTrue(new WebDriverWait(driver, Duration.ofSeconds(10)).until(d -> d.getCurrentUrl().contains("/inventory.html")), "Inventory URL was not reached"));
			extentTestThread.get().log(Status.PASS, "Login action performed successfully");
		} catch (Throwable t) {
			extentTestThread.get().log(Status.FAIL, "Error during login: " + t.getMessage());
			throw t;
		}
		
		try {

			explainedStep("Add configured product", "Cart badge shows one item", () -> homePage.selectProduct(testData.getTestData("3", "productName")),
					() -> Assert.assertEquals(new WebDriverWait(driver, Duration.ofSeconds(10)).until(d -> d.findElement(By.cssSelector(".shopping_cart_badge")).getText()), "1"));
			extentTestThread.get().log(Status.PASS, "Product is selected and is added to Cart successfully");
		} catch (Throwable t) {
			extentTestThread.get().log(Status.FAIL, "Error during adding products to Cart: " + t.getMessage());
			throw t;
		}
		
		try {

			explainedStep("Open cart", "Cart page is displayed", () -> homePage.clickOnCart(),
					() -> cartPage.assertCartPage(URL));
            support.explainable.ExplainableAiIntegration.record("Cart navigation verified", "Exact cart URL and page title",
                    "Navigation verified; product and quantity checks still pending", support.explainable.ExplainableAiAgent.Outcome.PASS, 0);
			extentTestThread.get().log(Status.PASS, "Cart Icon clicked successfully");
		} catch (Throwable t) {
			homePage.recordCartOutcome(false);
			extentTestThread.get().log(Status.FAIL, "Error during clicking Cart: " + t.getMessage());
			throw t;
		}
		
		try {

			explainedStep("Validate cart product", "Configured product is present in cart", () -> cartPage.validateCartpage(testData.getTestData("3", "productName")));
			homePage.recordCartOutcome(true);
            extentTestThread.get().log(Status.PASS, "Product, quantity and absence of extra items verified");
            support.explainable.ExplainableAiIntegration.record("Cart contents verified",
                    "Configured product, quantity one, no extra items",
                    "Verified product: " + testData.getTestData("3", "productName") + "; quantity: 1; no extra items",
                    support.explainable.ExplainableAiAgent.Outcome.PASS, 0);
		} catch (Throwable t) {
			homePage.recordCartOutcome(false);
            extentTestThread.get().log(Status.FAIL, "Error in validating the product " + t.getMessage());
			throw t;
		}
		
		try {

			explainedStep("Log out", "Login screen is displayed", () -> homePage.logOutFromApplication(),
					() -> Assert.assertTrue(new WebDriverWait(driver, Duration.ofSeconds(10)).until(d -> d.findElement(By.id("login-button")).isDisplayed()), "Login screen was not displayed"));
			extentTestThread.get().log(Status.PASS, "Logged Out from Application successfully");
		} catch (Throwable t) {
			extentTestThread.get().log(Status.FAIL, "Error in logging out from application " + t.getMessage());
			throw t;
		}

	}

	

}
