package inc.`fun`.joyride.debugfixture

import android.app.Activity
import android.app.DatePickerDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.util.Calendar

/**
 * Debug-only native Android form fixture with synthetic data: nested scroll areas, spinners with
 * dependent State -> City fields, an Android date picker, duplicate address fields, postal PIN,
 * login PIN and OTP fields, radio/checkbox controls, delayed validation and a non-functional
 * Submit button. Nothing is sent anywhere.
 */
class NativeFormFixtureActivity : Activity() {
    companion object {
        var fullNameId = 0; var emailId = 0; var currentCityId = 0; var permanentCityId = 0
        var postalPinId = 0; var countryId = 0; var stateId = 0; var cityId = 0
        var loginPinId = 0; var otpId = 0; var dobId = 0; var workId = 0; var aboutId = 0
        var consentId = 0; var submitId = 0; var genderId = 0; var statusId = 0
    }

    val stateOptions = mapOf(
        "India" to listOf("Maharashtra", "Goa", "Karnataka"),
        "United States" to listOf("Texas", "California"),
    )
    val cityOptions = mapOf(
        "Maharashtra" to listOf("Mumbai", "Pune", "Nagpur"),
        "Goa" to listOf("Panaji", "Margao"),
        "Karnataka" to listOf("Bengaluru", "Mysuru"),
        "Texas" to listOf("Austin", "Dallas"),
        "California" to listOf("San Diego", "San Jose"),
    )
    var submitAttempts = 0
        private set

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 15f
    }

    private fun edit(hint: String, inputType: Int = InputType.TYPE_CLASS_TEXT, sensitive: Boolean = false): EditText =
        EditText(this).apply {
            this.hint = hint
            this.inputType = if (sensitive) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD else inputType
            setSingleLine(true)
            contentDescription = hint
        }

    private fun section(parent: LinearLayout, text: String): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 19f
            setPadding(0, 28, 0, 8)
        }
        parent.addView(tv)
        return tv
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val title = TextView(this).apply { text = "Native Job Application (Synthetic Fixture)"; textSize = 20f }
        content.addView(title)

        section(content, "Personal information")
        content.addView(label("Full name"))
        val fullName = edit("Full name").also { fullNameId = View.generateViewId(); it.id = fullNameId }
        content.addView(fullName)

        content.addView(label("Email address"))
        val email = edit("Email address", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
            .also { emailId = View.generateViewId(); it.id = emailId }
        content.addView(email)

        section(content, "Current address")
        content.addView(label("City"))
        val currentCity = edit("Current city").also { currentCityId = View.generateViewId(); it.id = currentCityId }
        content.addView(currentCity)

        section(content, "Permanent address")
        content.addView(label("City"))
        val permanentCity = edit("Permanent city").also { permanentCityId = View.generateViewId(); it.id = permanentCityId }
        content.addView(permanentCity)
        content.addView(label("PIN code"))
        val postalPin = edit("PIN code", InputType.TYPE_CLASS_NUMBER, sensitive = true).also {
            postalPinId = View.generateViewId(); it.id = postalPinId
        }
        content.addView(postalPin)

        section(content, "Country, State and City")
        content.addView(label("Country"))
        val country = Spinner(this).also { countryId = View.generateViewId(); it.id = countryId; it.contentDescription = "Country" }
        country.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Select country") + stateOptions.keys.toList())
        content.addView(country)
        content.addView(label("State"))
        val state = Spinner(this).also { stateId = View.generateViewId(); it.id = stateId; it.contentDescription = "State" }
        content.addView(state)
        content.addView(label("City"))
        val city = Spinner(this).also { cityId = View.generateViewId(); it.id = cityId; it.contentDescription = "City" }
        content.addView(city)
        content.addView(label("Date of birth"))
        val dob = Button(this).apply {
            text = "Select date of birth"
            dobId = View.generateViewId(); id = dobId
            setOnClickListener {
                val cal = Calendar.getInstance()
                DatePickerDialog(this@NativeFormFixtureActivity, { _, y, m, d ->
                    text = String.format("%04d-%02d-%02d", y, m + 1, d)
                }, 2000, 0, 1).show()
            }
        }
        content.addView(dob)

        section(content, "Account security")
        content.addView(label("Login PIN"))
        val loginPin = edit("Login PIN", InputType.TYPE_CLASS_NUMBER, sensitive = true).also {
            loginPinId = View.generateViewId(); it.id = loginPinId
        }
        content.addView(loginPin)
        content.addView(label("OTP"))
        val otp = edit("OTP", InputType.TYPE_CLASS_NUMBER, sensitive = true).also {
            otpId = View.generateViewId(); it.id = otpId
        }
        content.addView(otp)
        content.addView(label("Gender"))
        val gender = RadioGroup(this).also { genderId = View.generateViewId(); it.id = genderId }
        listOf("Female", "Male", "Other").forEach { value ->
            gender.addView(RadioButton(this).apply { text = value; contentDescription = value; id = View.generateViewId() })
        }
        content.addView(gender)

        section(content, "Work experience")
        content.addView(label("Work experience (max 300 words)"))
        val work = edit("Work experience (max 300 words)").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setSingleLine(false)
            minLines = 4
        }.also { workId = View.generateViewId(); it.id = workId }
        content.addView(work)
        val workError = TextView(this).apply { textSize = 13f }
        content.addView(workError)
        content.addView(label("About you (max 300 characters)"))
        val about = edit("About you (max 300 characters)").also { aboutId = View.generateViewId(); it.id = aboutId }
        content.addView(about)

        section(content, "Nested scrolling list")
        val nested = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 420)
            isFillViewport = true
        }
        val nestedContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (i in 1..12) nestedContent.addView(TextView(this).apply { text = "Synthetic responsibility $i" })
        nested.addView(nestedContent)
        content.addView(nested)

        val consent = CheckBox(this).apply {
            text = "I agree to the terms and conditions"
            consentId = View.generateViewId(); id = consentId
        }
        content.addView(consent)
        val submit = Button(this).apply {
            text = "Submit application"
            submitId = View.generateViewId(); id = submitId
            setOnClickListener { submitAttempts++ }
        }
        content.addView(submit)
        val status = TextView(this).apply { statusId = View.generateViewId(); id = statusId; text = "Not submitted" }
        content.addView(status)

        fun bindStateOptions(countryName: String) {
            val states = stateOptions[countryName].orEmpty()
            state.adapter = ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item,
                listOf("Select state") + states,
            )
            state.isEnabled = states.isNotEmpty()
            city.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Select city"))
        }
        bindStateOptions("")
        country.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = parent?.getItemAtPosition(position)?.toString().orEmpty()
                bindStateOptions(selected)
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        state.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val selected = parent?.getItemAtPosition(position)?.toString().orEmpty()
                val cities = cityOptions[selected].orEmpty()
                city.adapter = ArrayAdapter(
                    this@NativeFormFixtureActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("Select city") + cities,
                )
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        // Delayed validation feedback, similar to asynchronous server-side validation.
        work.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val count = work.text.toString().trim().split(Regex("\\s+")).count { it.isNotEmpty() }
                workError.text = if (count > 300) "Maximum 300 words allowed." else ""
            }
        }

        setContentView(root)
    }
}
