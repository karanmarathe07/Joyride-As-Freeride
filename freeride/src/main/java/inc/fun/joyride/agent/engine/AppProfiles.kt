package inc.`fun`.joyride.agent.engine

import android.content.Context
import android.content.pm.PackageManager

enum class AppCategory {
    MESSAGING, EMAIL, BROWSER, SETTINGS, FINANCIAL, SHOPPING, SOCIAL, MEDIA, MAPS,
    PHONE, FILES, CAMERA, PRODUCTIVITY, SYSTEM, GENERIC,
}

/**
 * Behavioural hints for a package. Profiles deliberately contain no view ids or coordinates:
 * UI layouts change between versions, while workflows and risk categories stay stable.
 */
data class AppProfile(
    val packageName: String,
    val displayName: String,
    val category: AppCategory,
    val hints: List<String> = emptyList(),
    val sensitiveCategory: Boolean = category == AppCategory.FINANCIAL || category == AppCategory.SETTINGS,
) {
    fun promptHint(): String = buildString {
        append("category=").append(category.name.lowercase())
        if (sensitiveCategory) append(" sensitive=true")
        if (hints.isNotEmpty()) append("; ").append(hints.joinToString(" "))
    }.take(420)

    companion object {
        fun generic(packageName: String, label: String): AppProfile {
            val text = (label + " " + packageName).lowercase()
            val category = when {
                listOf("bank", "pay", "wallet", "upi", "finance", "credit", "loan", "card", "invest", "crypto")
                    .any { it in text } -> AppCategory.FINANCIAL
                listOf("chat", "messag", "sms", "whatsapp", "telegram", "signal").any { it in text } -> AppCategory.MESSAGING
                listOf("mail", "outlook", "gmail").any { it in text } -> AppCategory.EMAIL
                listOf("browser", "chrome", "firefox", "edge", "opera").any { it in text } -> AppCategory.BROWSER
                listOf("shop", "store", "amazon", "flipkart", "market", "cart").any { it in text } -> AppCategory.SHOPPING
                else -> AppCategory.GENERIC
            }
            return AppProfile(
                packageName = packageName,
                displayName = label.ifBlank { packageName.substringAfterLast('.') },
                category = category,
                hints = genericHints(category),
                sensitiveCategory = category == AppCategory.FINANCIAL,
            )
        }

        fun genericHints(category: AppCategory): List<String> = when (category) {
            AppCategory.MESSAGING, AppCategory.EMAIL, AppCategory.SOCIAL ->
                listOf("Sending, posting or sharing requires user confirmation.") +
                    "Use the visible compose field, verify the recipient before sending, and never guess hidden controls."
            AppCategory.BROWSER ->
                listOf("Web content often exposes few accessibility labels; rely on OCR/visual lines and scroll to load content.")
            AppCategory.SETTINGS ->
                listOf("Changing security, permissions, accounts or network settings requires user confirmation.")
            AppCategory.FINANCIAL, AppCategory.SHOPPING ->
                listOf("Financial or purchase steps are sensitive; confirm payment, transfer, order and card details with the user.")
            AppCategory.MEDIA ->
                listOf("Use visible search/play controls; wait briefly for media screens to finish loading.")
            AppCategory.MAPS ->
                listOf("Map canvas labels may only be visible via OCR; search fields still expose accessibility elements.")
            AppCategory.PHONE ->
                listOf("Dialing and sending messages are communication actions; confirm before sending.")
            AppCategory.FILES ->
                listOf("Deleting, moving or sharing files requires user confirmation; navigate folders via visible rows.")
            AppCategory.CAMERA ->
                listOf("Capture controls are icons; use content labels and avoid shutter unless requested.")
            AppCategory.PRODUCTIVITY ->
                listOf("Use visible fields and menus; saving/sharing documents follows confirmation rules.")
            AppCategory.SYSTEM ->
                listOf("System dialogs and permission prompts must only be accepted after explicit user confirmation.")
            AppCategory.GENERIC ->
                listOf("Prefer element ids from the current screenVersion; re-read the screen after dialogs, loading or errors.")
        }
    }
}

object AppProfileRegistry {
    private fun p(pkg: String, name: String, category: AppCategory, vararg hints: String) =
        AppProfile(pkg, name, category, hints.toList())

    private val profiles: Map<String, AppProfile> = listOf(
        p("com.whatsapp", "WhatsApp", AppCategory.MESSAGING,
            "Chat list uses bottom navigation; search chats from the top bar.",
            "Open a chat, focus the message field at the bottom, type, then review and confirm before tapping Send."),
        p("com.whatsapp.w4b", "WhatsApp Business", AppCategory.MESSAGING,
            "Open the chat, type in the message field at the bottom, and confirm before Send."),
        p("com.google.android.apps.messaging", "Messages", AppCategory.MESSAGING,
            "Start a chat from the compose button; review recipient and confirm before Send."),
        p("com.android.mms", "Messages", AppCategory.MESSAGING, "Confirm recipient and Send."),
        p("org.telegram.messenger", "Telegram", AppCategory.MESSAGING,
            "Use the search field on the chats screen; send buttons require confirmation."),
        p("com.facebook.orca", "Messenger", AppCategory.MESSAGING, "Confirm before sending a message."),
        p("com.google.android.gm", "Gmail", AppCategory.EMAIL,
            "Compose from the visible Compose button; fill To, Subject and body; sending requires confirmation."),
        p("com.microsoft.office.outlook", "Outlook", AppCategory.EMAIL,
            "Compose mail, fill recipients and message, and confirm before Send."),
        p("com.android.chrome", "Chrome", AppCategory.BROWSER,
            "The address/search bar is at the top; page content is often best read with OCR fallback."),
        p("org.mozilla.firefox", "Firefox", AppCategory.BROWSER,
            "Use the address bar; page content may need OCR fallback."),
        p("com.android.settings", "Settings", AppCategory.SETTINGS,
            "Use the Settings search field when available.",
            "Permission, security, account and network changes require explicit confirmation."),
        p("com.android.vending", "Google Play Store", AppCategory.SHOPPING,
            "Install, purchase and subscription actions require confirmation.",
            "Wait for download/install progress with wait or read_screen."),
        p("com.android.dialer", "Phone", AppCategory.PHONE, "Confirm before placing a call or sending a message."),
        p("com.google.android.dialer", "Phone", AppCategory.PHONE, "Confirm before placing a call or sending a message."),
        p("com.samsung.android.dialer", "Phone", AppCategory.PHONE, "Confirm before placing a call."),
        p("com.google.android.apps.maps", "Maps", AppCategory.MAPS,
            "Search for destinations in the top search field; map labels may need OCR."),
        p("com.google.android.youtube", "YouTube", AppCategory.MEDIA,
            "Use the search icon/field at the top; wait for results to load."),
        p("com.spotify.music", "Spotify", AppCategory.MEDIA, "Use Search in bottom navigation; wait for results."),
        p("com.instagram.android", "Instagram", AppCategory.SOCIAL,
            "Posting, commenting, following or messaging is externally visible and requires confirmation."),
        p("com.twitter.android", "X", AppCategory.SOCIAL, "Posting, replying or reposting requires confirmation."),
        p("com.facebook.katana", "Facebook", AppCategory.SOCIAL, "Posting, commenting or sharing requires confirmation."),
        p("com.google.android.apps.photos", "Photos", AppCategory.MEDIA, "Sharing or deleting photos requires confirmation."),
        p("com.google.android.calculator", "Calculator", AppCategory.PRODUCTIVITY, "Tap visible keys; read the display after each entry."),
        p("com.android.calculator2", "Calculator", AppCategory.PRODUCTIVITY, "Tap visible keys; read the display."),
        p("com.google.android.deskclock", "Clock", AppCategory.PRODUCTIVITY, "Alarms and timers use visible add/switch controls."),
        p("com.android.deskclock", "Clock", AppCategory.PRODUCTIVITY, "Alarms and timers use visible add/switch controls."),
        p("com.google.android.GoogleCamera", "Camera", AppCategory.CAMERA, "Only capture when asked; controls use content labels."),
        p("com.android.camera2", "Camera", AppCategory.CAMERA, "Only capture when asked."),
        p("com.google.android.apps.docs", "Google Drive", AppCategory.FILES, "Deleting, moving or sharing files requires confirmation."),
        p("com.google.android.documentsui", "Files", AppCategory.FILES, "Deleting, moving or sharing files requires confirmation."),
        p("com.android.documentsui", "Files", AppCategory.FILES, "Deleting, moving or sharing files requires confirmation."),
        p("com.google.android.apps.walletnfcrel", "Google Wallet", AppCategory.FINANCIAL, "Payments and card changes always require confirmation."),
        p("com.google.android.apps.nbu.paisa.user", "Google Pay", AppCategory.FINANCIAL, "Payments and bank changes always require confirmation."),
        p("com.phonepe.app", "PhonePe", AppCategory.FINANCIAL, "Payments and bank changes always require confirmation."),
        p("net.one97.paytm", "Paytm", AppCategory.FINANCIAL, "Payments and bank changes always require confirmation."),
        p("com.paypal.android.p2pmobile", "PayPal", AppCategory.FINANCIAL, "Payments always require confirmation."),
        p("com.squareup.cash", "Cash App", AppCategory.FINANCIAL, "Payments always require confirmation."),
        p("com.coinbase.android", "Coinbase", AppCategory.FINANCIAL, "Trades and transfers always require confirmation."),
        p("com.amazon.mShop.android.shopping", "Amazon", AppCategory.SHOPPING, "Placing orders and purchases require confirmation."),
        p("com.flipkart.android", "Flipkart", AppCategory.SHOPPING, "Placing orders and purchases require confirmation."),
        p("com.android.systemui", "System UI", AppCategory.SYSTEM, "Handle system panels/dialogs conservatively."),
        p("android", "Android System", AppCategory.SYSTEM, "System dialogs must only be accepted after confirmation."),
    ).associateBy { it.packageName }

    fun profileFor(packageName: String, label: String = ""): AppProfile {
        val builtIn = profiles[packageName]
        if (builtIn != null) {
            return if (label.isNotBlank() && builtIn.displayName.isBlank()) builtIn.copy(displayName = label) else builtIn
        }
        return AppProfile.generic(packageName, label)
    }

    fun isPermissionPackage(packageName: String): Boolean = packageName in setOf(
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
    )

    fun knownPackages(): Set<String> = profiles.keys
}

/** Android bridge for labels and hints. Labels are read from PackageManager without logging. */
object AppKnowledge {
    fun labelFor(context: Context, packageName: String): String {
        if (packageName.isBlank()) return ""
        val pm = context.packageManager
        return runCatching {
            val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(info).toString().trim()
        }.getOrNull().orEmpty().ifBlank {
            AppProfileRegistry.profileFor(packageName).displayName
        }
    }

    fun profileFor(context: Context, packageName: String): AppProfile {
        val label = labelFor(context, packageName)
        return AppProfileRegistry.profileFor(packageName, label)
    }

    fun promptHints(context: Context, packageName: String, permissionDialog: Boolean): String {
        if (permissionDialog) {
            return "Permission dialog detected. Granting/accepting requires explicit user confirmation; denying is safe. " +
                "Explain which permission is requested before asking."
        }
        if (packageName.isBlank()) return ""
        return profileFor(context, packageName).promptHint()
    }
}
