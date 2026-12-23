package inc.`fun`.joyride.debugfixture

import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.Spinner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** On-device fixture smoke tests. Run with `:freeride:connectedDebugAndroidTest`. */
@RunWith(AndroidJUnit4::class)
class FormFixtureInstrumentationTest {
    @Test fun webFixtureLoadsAndFinalSubmitIsBlocked() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val html = context.assets.open("form_fixture.html").bufferedReader().use { it.readText() }
        assertTrue(html.contains("workExperience"))
        assertTrue(html.contains("citySearch"))
        assertTrue(html.contains("SUBMIT BLOCKED IN FIXTURE"))

        ActivityScenario.launch(WebFormFixtureActivity::class.java).use { scenario ->
            val result = AtomicReference<String?>(null)
            scenario.onActivity { activity ->
                activity.webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        view.evaluateJavascript(
                            "(function(){return {" +
                                "title:document.title," +
                                "fields:window.__formFixture?window.__formFixture.fields():-1," +
                                "submitted:window.__formFixture?window.__formFixture.submitted():true," +
                                "submittedFlag:window.__submitted===true," +
                                "hasWork:!!document.getElementById('workExperience')," +
                                "hasSearch:!!document.getElementById('citySearch')," +
                                "hasCountry:!!document.getElementById('country')," +
                                "hasState:!!document.getElementById('state')," +
                                "hasPin:!!document.getElementById('postalPin')," +
                                "hasLoginPin:!!document.getElementById('loginPin')," +
                                "hasOtp:!!document.getElementById('otp')," +
                                "hasConsent:!!document.getElementById('consent')," +
                                "hasSubmit:!!document.getElementById('submitBtn')" +
                                "};})()",
                        ) { value -> result.set(value) }
                    }
                }
                activity.webView.loadUrl("file:///android_asset/form_fixture.html")
            }
            val deadline = System.currentTimeMillis() + 10_000
            while (result.get() == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(100)
            }
            val json = result.get()
            assertNotNull("WebView did not finish loading the fixture", json)
            val text = json.orEmpty()
            assertTrue(text, text.contains("Job Application"))
            assertTrue(text, text.contains("\"submitted\":false"))
            assertTrue(text, text.contains("\"submittedFlag\":false"))
            assertTrue(text, text.contains("\"hasWork\":true"))
            assertTrue(text, text.contains("\"hasSearch\":true"))
            assertTrue(text, text.contains("\"hasCountry\":true"))
            assertTrue(text, text.contains("\"hasState\":true"))
            assertTrue(text, text.contains("\"hasPin\":true"))
            assertTrue(text, text.contains("\"hasLoginPin\":true"))
            assertTrue(text, text.contains("\"hasOtp\":true"))
            assertTrue(text, text.contains("\"hasConsent\":true"))
            assertTrue(text, text.contains("\"hasSubmit\":true"))
        }
    }

    @Test fun nativeFixtureRendersFieldsDependentSpinnersAndNeverSends() {
        ActivityScenario.launch(NativeFormFixtureActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val fullName = activity.findViewById<EditText>(NativeFormFixtureActivity.fullNameId)
                assertNotNull(fullName)
                assertNotNull(activity.findViewById<EditText>(NativeFormFixtureActivity.workId))
                assertNotNull(activity.findViewById<EditText>(NativeFormFixtureActivity.aboutId))
                assertNotNull(activity.findViewById<EditText>(NativeFormFixtureActivity.postalPinId))
                assertNotNull(activity.findViewById<EditText>(NativeFormFixtureActivity.loginPinId))
                assertNotNull(activity.findViewById<EditText>(NativeFormFixtureActivity.otpId))
                assertNotNull(activity.findViewById<Button>(NativeFormFixtureActivity.dobId))

                val consent = activity.findViewById<CheckBox>(NativeFormFixtureActivity.consentId)
                assertFalse("Consent must start unchecked", consent.isChecked)

                val country = activity.findViewById<Spinner>(NativeFormFixtureActivity.countryId)
                country.setSelection(1) // India
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val state = activity.findViewById<Spinner>(NativeFormFixtureActivity.stateId)
                assertEquals(listOf("Select state", "Maharashtra", "Goa", "Karnataka"), spinnerItems(state))
                assertTrue(state.isEnabled)
                state.setSelection(1) // Maharashtra
            }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val city = activity.findViewById<Spinner>(NativeFormFixtureActivity.cityId)
                assertEquals(listOf("Select city", "Mumbai", "Pune", "Nagpur"), spinnerItems(city))

                val submit = activity.findViewById<Button>(NativeFormFixtureActivity.submitId)
                assertEquals("Submit application", submit.text.toString())
                submit.performClick()
                assertEquals(1, activity.submitAttempts)
            }
        }
    }

    private fun spinnerItems(spinner: Spinner): List<String> =
        (0 until spinner.adapter.count).map { spinner.adapter.getItem(it).toString() }

    @Suppress("unused")
    private fun visibility(view: View): Int = view.visibility
}
