package com.tulipskun.droidime

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.Log
import java.io.File
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.pm.PackageManager
import android.widget.Toast
import rikka.shizuku.Shizuku
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var setupStatus: TextView
    private lateinit var updateButton: TextView
    private lateinit var downloadProgress: ProgressBar
    @Volatile private var downloading = false
    @Volatile private var destroyed = false
    private lateinit var remoteMcpStatus: TextView
    private lateinit var remoteMcpToggle: TextView
    private lateinit var remoteTunnelToggle: TextView
    private lateinit var remoteTunnelStatus: TextView
    private lateinit var remoteLiveStatus: TextView
    private lateinit var remoteEndpoint: TextView
    private lateinit var tokenSavedStatus: TextView
    private lateinit var webhookField: EditText
    private lateinit var webhookStatus: TextView
    private lateinit var sendWebhookButton: TextView
    private lateinit var copyCurlButton: TextView
    private lateinit var gameStatus: TextView
    private lateinit var gameStartButton: TextView
    private lateinit var geminiKeyStatus: TextView
    private var gameAgent: GameAgent? = null
    private val remotePrefs by lazy { getSharedPreferences("droid_mcp", MODE_PRIVATE) }
    private val remoteStatusHandler = Handler(Looper.getMainLooper())
    private val remoteStatusPoll = object : Runnable {
        override fun run() {
            if (!destroyed) {
                refreshRemoteStatus()
                remoteStatusHandler.postDelayed(this, 1000)
            }
        }
    }
    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST) runOnUiThread {
            Toast.makeText(this, if (grantResult == PackageManager.PERMISSION_GRANTED) "Shizuku authorized" else "Shizuku permission denied", Toast.LENGTH_SHORT).show()
            refreshRemoteStatus()
        }
    }

    private val preferences by lazy {
        getSharedPreferences("keyboard_settings", MODE_PRIVATE)
    }

    // Width of a settings pane: full column on compact windows, detail column on wide ones.
    private var settingsContentWidth = 0
    // In compact layout, system Back returns to the settings overview before leaving the app.
    private var settingsBackToOverview = false
    private var settingsGoOverview: (() -> Unit)? = null

    // The settings screen follows the same light/dark/system choice as the keyboard.
    private val dark by lazy {
        when (preferences.getString("theme", "system")) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
    }
    private val bgColor get() = if (dark) Color.rgb(20, 21, 24) else Color.rgb(244, 246, 250)
    private val cardColor get() = if (dark) Color.rgb(36, 38, 43) else Color.WHITE
    private val headingColor get() = if (dark) Color.rgb(238, 240, 245) else Color.rgb(27, 35, 52)
    private val sectionColor get() = if (dark) Color.rgb(232, 234, 240) else Color.rgb(31, 40, 58)
    private val mutedColor get() = if (dark) Color.rgb(160, 167, 180) else Color.rgb(105, 113, 128)
    private val bodyColor get() = if (dark) Color.rgb(185, 191, 203) else Color.rgb(82, 91, 108)
    private val inputColor get() = if (dark) Color.rgb(52, 54, 60) else Color.rgb(245, 247, 251)
    private val okColor get() = if (dark) Color.rgb(98, 201, 150) else Color.rgb(36, 125, 84)
    private val selectedNavColor get() = if (dark) Color.rgb(41, 62, 107) else Color.rgb(220, 231, 255)
    private val pressedColor get() = if (dark) Color.rgb(52, 58, 70) else Color.rgb(224, 231, 242)
    private val dividerColor get() = if (dark) Color.rgb(55, 59, 68) else Color.rgb(226, 231, 239)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(if (dark) R.style.AppThemeDark else R.style.AppTheme)
        super.onCreate(savedInstanceState)

        val density = resources.displayMetrics.density
        val widthPx = resources.displayMetrics.widthPixels
        val wide = widthPx / density >= 600f
        val horizontalPadding = dp(SettingsLayout.horizontalPaddingDp(widthPx / density))
        settingsContentWidth = if (wide) {
            (widthPx - dp(280) - horizontalPadding * 2).coerceAtMost(dp(600)).coerceAtLeast(1)
        } else {
            SettingsLayout.contentWidthPx(widthPx, density)
        }
        // Each destination owns its own pane. The overview lists destinations; it does not
        // concatenate every control into one endless scroll (Android settings guidance).
        fun settingsPane() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(horizontalPadding, dp(14), horizontalPadding, dp(24))
        }
        val keyboardContent = settingsPane()
        val mcpContent = settingsPane()
        val appContent = settingsPane()

        val setupCard = settingsSection()
        setupCard.addView(sectionTitle("Keyboard setup"))
        setupStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(bodyColor)
            setPadding(0, dp(4), 0, dp(12))
        }
        setupCard.addView(setupStatus)
        setupCard.addView(actionButton("Enable DroidIME") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        setupCard.addView(actionButton("Select DroidIME") {
            val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            manager.showInputMethodPicker()
        })

        val gameCard = card()
        gameCard.addView(sectionTitle("Game agent · Gemini Decision 2"))
        gameCard.addView(TextView(this).apply {
            text = "Plays the current game on this device. It takes a local screenshot, asks " +
                "Gemini Decision 2 which way to move, and sends the answer through Shizuku. " +
                "The Gemini key is stored encrypted with Android Keystore."
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(6))
        })

        val geminiKeyField = EditText(this).apply {
            hint = "Paste Gemini API key"
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
        }
        gameCard.addView(geminiKeyField, LinearLayout.LayoutParams(-1, -2))
        geminiKeyStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, dp(5), 0, 0)
        }
        gameCard.addView(geminiKeyStatus)
        gameCard.addView(actionButton("Save Gemini API key") {
            val value = geminiKeyField.text.toString().trim()
            if (value.isBlank()) {
                Toast.makeText(this, "Gemini API key is required", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    GeminiKeyStore.save(this, value)
                    geminiKeyField.text.clear()
                    refreshRemoteStatus()
                } catch (error: Throwable) {
                    Toast.makeText(this, error.message ?: "Unable to save Gemini API key", Toast.LENGTH_LONG).show()
                }
            }
        })
        gameCard.addView(actionButton("Clear saved Gemini API key") {
            GeminiKeyStore.clear(this)
            refreshRemoteStatus()
        })

        val maxStepsField = EditText(this).apply {
            hint = "max steps"
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(remotePrefs.getInt("game_agent_max_steps", 300).toString())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
        }
        gameCard.addView(TextView(this).apply {
            text = "Maximum steps"
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(10), 0, dp(5))
        })
        gameCard.addView(maxStepsField, LinearLayout.LayoutParams(-1, -2))
        gameStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(bodyColor)
            setPadding(0, dp(8), 0, dp(2))
        }
        gameCard.addView(gameStatus)
        gameStartButton = actionButton("Start game agent") {
            if (gameAgent?.isRunning() == true) {
                gameAgent?.stop()
                refreshRemoteStatus()
                return@actionButton
            }
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                requestShizuku()
                return@actionButton
            }
            val key = try { GeminiKeyStore.read(this) } catch (_: Throwable) { null }
            if (key.isNullOrBlank()) {
                gameStatus.text = "Save a Gemini API key first"
                return@actionButton
            }
            val maxSteps = maxStepsField.text.toString().toIntOrNull()?.coerceIn(1, 10_000) ?: 300
            remotePrefs.edit().putInt("game_agent_max_steps", maxSteps).apply()
            val agent = GameAgent(
                applicationContext,
                ShizukuBridge(applicationContext, remotePrefs),
                key
            )
            gameAgent?.stop()
            gameAgent = agent
            agent.start(maxSteps)
            refreshRemoteStatus()
        }
        gameCard.addView(gameStartButton)

        val remoteCard = card()
        remoteCard.addView(sectionTitle("Remote control · MCP"))
        remoteCard.addView(TextView(this).apply {
            text = "Expose Android control tools at https://${DeviceEndpoint.HOST}/<device-name>. " +
                "Every request must carry the bearer token below; the client is locked out without it."
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(9))
        })
        remoteMcpStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(bodyColor)
            setPadding(0, dp(3), 0, dp(5))
        }
        remoteCard.addView(remoteMcpStatus)
        remoteMcpToggle = actionButton("Start MCP Server") { toggleMcpServer() }
        remoteCard.addView(remoteMcpToggle)
        val portField = EditText(this).apply {
            hint = "MCP port"
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(CloudflareTunnelConfig.localPort(this@MainActivity).toString())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
        }
        remoteCard.addView(TextView(this).apply {
            text = "Local MCP port (default ${CloudflareTunnelConfig.LOCAL_PORT})"
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(10), 0, dp(5))
        })
        remoteCard.addView(portField, LinearLayout.LayoutParams(-1, -2))
        remoteCard.addView(TextView(this).apply {
            text = "The public tunnel forwards to this port. After changing it, run Provision Named Tunnel again so the tunnel uses the new port."
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, dp(5), 0, dp(4))
        })
        remoteCard.addView(actionButton("Save MCP port") {
            val port = portField.text.toString().toIntOrNull()
            if (port == null || port !in 1024..65535) {
                Toast.makeText(this, "Use a port between 1024 and 65535", Toast.LENGTH_SHORT).show()
            } else {
                val previous = CloudflareTunnelConfig.localPort(this)
                if (previous != port) {
                    stopService(Intent(this, CloudflareTunnelService::class.java))
                    stopService(Intent(this, McpService::class.java))
                }
                remotePrefs.edit().putInt(CloudflareTunnelConfig.PORT_KEY, port).apply()
                portField.setText(port.toString())
                refreshRemoteStatus()
                if (previous != port) {
                    Toast.makeText(this, "MCP port changed to $port", Toast.LENGTH_SHORT).show()
                }
            }
        })
        remoteCard.addView(sectionTitle("Device access"))
        remoteCard.addView(actionButton("Connect / authorize Shizuku") { requestShizuku() })
        remoteCard.addView(prefSwitch("Show pointer where the agent taps", "pointer_overlay", true))
        remoteCard.addView(TextView(this).apply {
            text = "The pointer needs the \"display over other apps\" permission. " +
                "Without it every tool still works, the pointer is just invisible."
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(6))
        })
        remoteCard.addView(actionButton("Allow display over other apps") { requestOverlayPermission() })
        remoteLiveStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(bodyColor)
            setPadding(0, dp(12), 0, dp(4))
        }
        remoteCard.addView(sectionTitle("Screen sharing"))
        remoteCard.addView(remoteLiveStatus)
        remoteCard.addView(actionButton("Share this screen live") { requestScreenShare() })
        remoteCard.addView(TextView(this).apply {
            text = "Without this, a viewer gets about one frame a second. With it, the phone " +
                "sends its own frames and the picture moves. Android asks once per session; " +
                "a reboot ends it."
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(6))
        })
        remoteCard.addView(sectionTitle("Public endpoint"))
        val deviceNameField = EditText(this).apply {
            hint = "device-name"
            textSize = 15f
            setSingleLine(true)
            setText(DeviceEndpoint.getOrCreateName(this@MainActivity))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
        }
        remoteCard.addView(TextView(this).apply {
            text = "Device name"
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(12), 0, dp(5))
        })
        remoteCard.addView(deviceNameField, LinearLayout.LayoutParams(-1, -2))
        remoteCard.addView(TextView(this).apply {
            text = "Public endpoint: https://${DeviceEndpoint.HOST}/<device-name>"
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, dp(5), 0, dp(2))
        })
        remoteCard.addView(actionButton("Save device name") {
            val deviceName = DeviceEndpoint.normalize(deviceNameField.text.toString())
            if (!DeviceEndpoint.isValid(deviceName)) {
                Toast.makeText(this, "Use 1–32 lowercase letters, numbers or hyphens", Toast.LENGTH_SHORT).show()
            } else {
                val previousName = DeviceEndpoint.getOrCreateName(this)
                if (previousName != deviceName) {
                    stopService(Intent(this, CloudflareTunnelService::class.java))
                    stopService(Intent(this, McpService::class.java))
                }
                remotePrefs.edit().putString("device_name", deviceName).apply()
                deviceNameField.setText(deviceName)
                refreshRemoteStatus()
            }
        })
        remoteCard.addView(sectionTitle("Cloudflare Tunnel"))
        // A plain field, deliberately. As a password field it masked what was
        // pasted and, on at least one phone, silently dropped most of an injected
        // key sequence: a 53-character token arrived as five and "Provision Named
        // Tunnel" failed with "Authentication failed", which reads as a bad key
        // rather than a bad paste. The token is a secret either way — it is stored
        // encrypted the moment it is saved — and being able to see it while
        // pasting it is what makes a wrong paste visible instead of mysterious.
        val apiTokenField = EditText(this).apply {
            hint = "Paste Cloudflare API token (CF_TOKEN)"
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
        }
        remoteCard.addView(TextView(this).apply {
            text = "Cloudflare API token (CF_TOKEN)"
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(12), 0, dp(5))
        })
        remoteCard.addView(TextView(this).apply {
            text = "Required permissions: Cloudflare Tunnel Edit/Write, DNS Edit/Write, Workers KV Storage Edit/Write, and Access Apps and Policies Edit/Write. The token is encrypted with Android Keystore."
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(7))
        })
        remoteCard.addView(apiTokenField, LinearLayout.LayoutParams(-1, -2))
        tokenSavedStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, dp(5), 0, 0)
        }
        remoteCard.addView(tokenSavedStatus)
        remoteCard.addView(actionButton("Save CF_TOKEN") {
            val value = apiTokenField.text.toString().trim()
            if (value.isBlank()) {
                Toast.makeText(this, "Cloudflare API token is required", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    CloudflareApiTokenStore.save(this, value)
                    apiTokenField.text.clear()
                    refreshRemoteStatus()
                } catch (error: Throwable) {
                    Toast.makeText(this, error.message ?: "Unable to save CF_TOKEN", Toast.LENGTH_LONG).show()
                }
            }
        })
        remoteCard.addView(actionButton("Clear saved CF_TOKEN") {
            AlertDialog.Builder(this)
                .setTitle("Delete Cloudflare API token?")
                .setMessage("Existing Tunnel credentials remain saved. Automatic provisioning will require a new CF_TOKEN.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    CloudflareApiTokenStore.clear(this)
                    refreshRemoteStatus()
                }.show()
        })
        remoteCard.addView(actionButton("Provision Named Tunnel") {
            val deviceName = DeviceEndpoint.normalize(deviceNameField.text.toString())
            if (!DeviceEndpoint.isValid(deviceName)) {
                Toast.makeText(this, "Enter a valid device name first", Toast.LENGTH_SHORT).show()
            } else {
                val previousName = DeviceEndpoint.getOrCreateName(this)
                if (previousName != deviceName) {
                    stopService(Intent(this, CloudflareTunnelService::class.java))
                    stopService(Intent(this, McpService::class.java))
                }
                remotePrefs.edit().putString("device_name", deviceName).apply()
                provisionNamedTunnel(deviceName)
            }
        })
        remoteCard.addView(actionButton("Clear saved Tunnel token") {
            AlertDialog.Builder(this)
                .setTitle("Delete saved Tunnel token?")
                .setMessage("The Named Tunnel will stop working until it is provisioned again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ ->
                    stopService(Intent(this, CloudflareTunnelService::class.java))
                    TunnelTokenStore.clear(this)
                    tokenSavedStatus.text = "Tunnel token cleared"
                    refreshRemoteStatus()
                }.show()
        })
        remoteTunnelStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(bodyColor)
            setPadding(0, dp(12), 0, dp(4))
        }
        remoteCard.addView(remoteTunnelStatus)
        remoteTunnelToggle = actionButton("Start Named Tunnel") { toggleNamedTunnel() }
        remoteCard.addView(remoteTunnelToggle)
        remoteEndpoint = TextView(this).apply {
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(7), 0, dp(4))
        }
        remoteCard.addView(remoteEndpoint)
        remoteCard.addView(actionButton("Copy MCP endpoint") {
            val url = remoteEndpoint.text.toString().removePrefix("Endpoint: ").trim()
            if (url.startsWith("https://") || url.startsWith("http://")) {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("DroidIME MCP", url))
                Toast.makeText(this, "MCP endpoint copied", Toast.LENGTH_SHORT).show()
            }
        })
        remoteCard.addView(TextView(this).apply {
            text = "Clients must send Authorization: Bearer <token>. The token is random per install; " +
                "rotate it here to lock out anything still holding the old one."
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, dp(10), 0, dp(4))
        })
        remoteCard.addView(actionButton("Copy MCP token") {
            val token = AuthToken.getOrCreate(PrefsTokenStore(this))
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("DroidIME MCP token", token))
            Toast.makeText(this, "MCP token copied", Toast.LENGTH_SHORT).show()
        })
        remoteCard.addView(actionButton("Rotate MCP token") {
            AlertDialog.Builder(this)
                .setTitle("Rotate MCP token?")
                .setMessage("Every client using the current token stops working until it is updated, and the MCP server restarts.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Rotate") { _, _ ->
                    AuthToken.rotate(PrefsTokenStore(this))
                    stopService(Intent(this, McpService::class.java))
                    refreshRemoteStatus()
                    Toast.makeText(this, "MCP token rotated. Copy the new token to your client.", Toast.LENGTH_LONG).show()
                }.show()
        })
        remoteCard.addView(sectionTitle("Webhook"))
        webhookField = EditText(this).apply {
            hint = "https://example.com/webhook"
            textSize = 15f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setText(remotePrefs.getString("webhook_url", ""))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    remotePrefs.edit().putString("webhook_url", text.toString().trim()).apply()
                    updateWebhookButtons()
                }
            }
        }
        remoteCard.addView(TextView(this).apply {
            text = "Webhook URL"
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(12), 0, dp(5))
        })
        remoteCard.addView(webhookField, LinearLayout.LayoutParams(-1, -2))
        webhookStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(mutedColor)
            setPadding(0, dp(5), 0, dp(2))
        }
        remoteCard.addView(webhookStatus)
        sendWebhookButton = actionButton("Send MCP URL to webhook") { sendMcpUrlToWebhook() }
        remoteCard.addView(sendWebhookButton)
        copyCurlButton = actionButton("Copy webhook cURL command") { copyWebhookCurl() }
        remoteCard.addView(copyCurlButton)
        val autoStart = Switch(this).apply {
            text = "Start MCP and Named Tunnel after reboot"
            textSize = 14f
            isChecked = remotePrefs.getBoolean("auto_start", false)
            setOnCheckedChangeListener { _, checked -> remotePrefs.edit().putBoolean("auto_start", checked).apply() }
        }
        remoteCard.addView(autoStart)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        refreshRemoteStatus()

        val testCard = settingsSection()
        testCard.addView(sectionTitle("Try the keyboard"))
        testCard.addView(TextView(this).apply {
            text = "Tap the field and type to verify the active keyboard."
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(10))
        })
        testCard.addView(EditText(this).apply {
            hint = "Type something…"
            textSize = 16f
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
        })

        val languageCard = settingsSection()
        languageCard.addView(sectionTitle("Languages"))
        val thaiCheck = Switch(this).apply {
            isChecked = preferences.getBoolean("language_th", true)
            contentDescription = "ไทย"
        }
        val englishCheck = Switch(this).apply {
            isChecked = preferences.getBoolean("language_en", true)
            contentDescription = "English"
        }
        thaiCheck.setOnCheckedChangeListener { _, checked ->
            if (!checked && !englishCheck.isChecked) {
                thaiCheck.isChecked = true
            } else {
                preferences.edit().putBoolean("language_th", checked).apply()
            }
        }
        englishCheck.setOnCheckedChangeListener { _, checked ->
            if (!checked && !thaiCheck.isChecked) {
                englishCheck.isChecked = true
            } else {
                preferences.edit().putBoolean("language_en", checked).apply()
            }
        }
        languageCard.addView(switchRow("ไทย", thaiCheck))
        languageCard.addView(divider())
        languageCard.addView(switchRow("English", englishCheck))

        val sizeCard = settingsSection()
        val currentHeight = preferences.getInt("keyboard_height_dp", 320).coerceIn(220, 360)
        val heightLabel = sectionTitle("Keyboard height · ${currentHeight} dp")
        sizeCard.addView(heightLabel)
        sizeCard.addView(SeekBar(this).apply {
            max = 140
            progress = currentHeight - 220
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val height = 220 + progress
                    heightLabel.text = "Keyboard height · ${height} dp"
                    preferences.edit().putInt("keyboard_height_dp", height).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })

        sizeCard.addView(divider())
        sizeCard.addView(sectionTitle("One-handed mode"))
        val currentOneHanded = preferences.getString("one_handed", "off") ?: "off"
        val oneHandedGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        listOf("off" to "Off", "left" to "Left", "right" to "Right").forEach { (value, name) ->
            oneHandedGroup.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                textSize = 15f
                tag = value
                isChecked = value == currentOneHanded
            })
        }
        oneHandedGroup.setOnCheckedChangeListener { group, checkedId ->
            val value = group.findViewById<RadioButton>(checkedId)?.tag as? String
            if (value != null) preferences.edit().putString("one_handed", value).apply()
        }
        sizeCard.addView(oneHandedGroup)

        val themeCard = settingsSection()
        themeCard.addView(sectionTitle("Keyboard theme"))
        val currentTheme = preferences.getString("theme", "system")
        val themeGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        listOf("system" to "Follow system", "light" to "Light", "dark" to "Dark").forEach { (value, name) ->
            themeGroup.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                textSize = 15f
                tag = value
                isChecked = value == currentTheme
            })
        }
        themeGroup.setOnCheckedChangeListener { group, checkedId ->
            val value = group.findViewById<RadioButton>(checkedId)?.tag as? String
            if (value != null && value != preferences.getString("theme", "system")) {
                preferences.edit().putString("theme", value).apply()
                recreate()
            }
        }
        themeCard.addView(themeGroup)

        val autoCorrectCard = settingsSection()
        autoCorrectCard.addView(sectionTitle("Auto-correction"))
        val currentCorrection = preferences.getString("auto_correct_level", "moderate")
        val correctionGroup = RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
        listOf(
            "off" to "Off", "conservative" to "Conservative",
            "moderate" to "Moderate", "aggressive" to "Aggressive"
        ).forEach { (value, name) ->
            correctionGroup.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                textSize = 15f
                tag = value
                isChecked = value == currentCorrection
            })
        }
        correctionGroup.setOnCheckedChangeListener { group, checkedId ->
            val value = group.findViewById<RadioButton>(checkedId)?.tag as? String
            if (value != null) preferences.edit().putString("auto_correct_level", value).apply()
        }
        autoCorrectCard.addView(correctionGroup)

        val feedbackCard = settingsSection()
        feedbackCard.addView(sectionTitle("Feedback"))
        feedbackCard.addView(prefSwitch("Vibrate on key press", "haptics", true))
        feedbackCard.addView(divider())
        val currentStrength = preferences.getInt("haptic_ms", 15).coerceIn(5, 50)
        val strengthLabel = TextView(this).apply {
            text = "Vibration strength · $currentStrength ms"
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(6), 0, 0)
        }
        feedbackCard.addView(strengthLabel)
        feedbackCard.addView(SeekBar(this).apply {
            max = 45
            progress = currentStrength - 5
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val ms = 5 + progress
                    strengthLabel.text = "Vibration strength · $ms ms"
                    preferences.edit().putInt("haptic_ms", ms).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })
        feedbackCard.addView(divider())
        feedbackCard.addView(prefSwitch("Sound on key press", "key_sound", false))

        val typingCard = settingsSection()
        typingCard.addView(sectionTitle("Typing"))
        listOf(
            "Word suggestions (Thai and English)" to "suggestions" to true,
            "Glide typing (Thai and English)" to "glide_typing" to true,
            "Auto-capitalize (English)" to "auto_caps" to true,
            "Double space inserts a period (English)" to "double_space_period" to true,
            "Show key hints (long-press to type)" to "key_hints" to true,
            "Number row on English keyboard" to "number_row_en" to true,
            "Number row on Thai keyboard" to "number_row_th" to false,
            "Clipboard history (tap the clipboard icon)" to "clipboard" to true
        ).forEach { (entry, default) ->
            val (label, key) = entry
            typingCard.addView(prefSwitch(label, key, default))
            typingCard.addView(divider())
        }

        val dictionaryCard = settingsSection()
        dictionaryCard.addView(sectionTitle("Dictionary"))
        dictionaryCard.addView(TextView(this).apply {
            text = "Search words in the built-in Thai and English dictionaries and your personal dictionary."
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(8))
        })
        val dictionaryQuery = EditText(this).apply {
            hint = "Enter a word to search"
            textSize = 15f
            maxLines = 1
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(inputColor, dp(10))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        dictionaryCard.addView(dictionaryQuery, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(7)
        })
        val dictionaryResult = TextView(this).apply {
            text = "Search to check whether a word is stored."
            textSize = 13f
            setTextColor(bodyColor)
            setPadding(0, dp(8), 0, 0)
        }
        val runDictionarySearch = {
            searchDictionary(dictionaryQuery.text.toString(), dictionaryResult)
        }
        dictionaryCard.addView(actionButton("Search dictionary", runDictionarySearch))
        dictionaryQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                runDictionarySearch()
                true
            } else false
        }
        dictionaryCard.addView(dictionaryResult)

        val learningCard = settingsSection()
        learningCard.addView(sectionTitle("Touch coordinate learning"))
        val eventCount = preferences.getString("touch_history", "").orEmpty().lineSequence().count { it.isNotBlank() }
        learningCard.addView(TextView(this).apply {
            text = "Recorded touch and glide coordinates: $eventCount events (maximum 3,000).\nCoordinates are normalized to the keyboard area (0.0–1.0), with local pixel positions for key taps. Corrections are marked when Backspace is used shortly after a touch. No typed message content is stored."
            textSize = 13f
            setTextColor(bodyColor)
            setPadding(0, dp(2), 0, dp(10))
        })
        learningCard.addView(actionButton("Export touch data (JSON)") { exportTouchHistory() })
        learningCard.addView(actionButton("Clear touch data") {
            AlertDialog.Builder(this)
                .setTitle("Clear touch data?")
                .setMessage("All recorded key positions and glide paths will be deleted.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    preferences.edit().remove("touch_history").apply()
                    recreate()
                }
                .show()
        })

        val updateCard = settingsSection()
        updateCard.addView(sectionTitle("App update"))
        status = TextView(this).apply {
            text = getString(R.string.update_current, BuildConfig.VERSION_NAME)
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, dp(2), 0, dp(10))
        }
        updateCard.addView(status)
        downloadProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        updateCard.addView(downloadProgress, LinearLayout.LayoutParams(-1, dp(6)).apply {
            bottomMargin = dp(10)
        })
        updateButton = actionButton("Check for updates") { checkForUpdate() }
        updateCard.addView(updateButton)

        val logCard = settingsSection()
        logCard.addView(sectionTitle("Diagnostic log"))
        logCard.addView(TextView(this).apply {
            text = "Crash reports are stored inside the app and remain available after a restart."
            textSize = 13f
            setTextColor(mutedColor)
            setPadding(0, 0, 0, dp(8))
        })
        logCard.addView(actionButton("View / copy crash log") { showCrashLog() })

        // Android settings guidance: an overview list of destinations, one pane per category,
        // and list-detail on wide windows instead of one long mixed scroll.
        data class Destination(
            val title: String, val caption: String, val icon: String, val pane: LinearLayout
        )
        val destinations = listOf(
            Destination(
                "Keyboard", "Layout, languages, typing, dictionary and app updates",
                "⌨", keyboardContent
            ),
            Destination(
                "MCP", "MCP server, Tunnel, device access and the game agent",
                "↗", mcpContent
            ),
            Destination(
                "App", "Updates and diagnostics for DroidIME itself",
                "ⓘ", appContent
            )
        )
        keyboardContent.apply {
            addView(setupCard, sectionParams())
            addView(languageCard, sectionParams())
            addView(testCard, sectionParams())
            addView(sizeCard, sectionParams())
            addView(themeCard, sectionParams())
            addView(autoCorrectCard, sectionParams())
            addView(typingCard, sectionParams())
            addView(feedbackCard, sectionParams())
            addView(dictionaryCard, sectionParams())
            addView(learningCard, sectionParams())
        }
        mcpContent.addView(remoteCard, sectionParams())
        mcpContent.addView(gameCard, sectionParams())
        appContent.apply {
            addView(updateCard, sectionParams())
            addView(logCard, sectionParams())
        }

        var onSelect: (Destination) -> Unit = {}
        val navRows = LinkedHashMap<String, View>()
        fun navigationRow(destination: Destination) = LinearLayout(this).apply {
            tag = destination.title
            navRows[destination.title] = this
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(15), dp(16), dp(15))
            background = stateBackground(cardColor, pressedColor, dp(12))
            isClickable = true
            isFocusable = true
            contentDescription = destination.title
            addView(TextView(this@MainActivity).apply {
                text = destination.icon
                textSize = 24f
                setTextColor(headingColor)
                setPadding(0, 0, dp(16), 0)
            }, LinearLayout.LayoutParams(-2, -2, 0f).apply { gravity = Gravity.CENTER_VERTICAL })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = destination.title; textSize = 16f; setTextColor(headingColor)
                })
                addView(TextView(this@MainActivity).apply {
                    text = destination.caption; textSize = 13f; setTextColor(mutedColor)
                    setPadding(0, dp(3), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(TextView(this@MainActivity).apply {
                text = "›"; textSize = 24f; setTextColor(mutedColor)
            }, LinearLayout.LayoutParams(-2, -2, 0f).apply { gravity = Gravity.CENTER_VERTICAL })
            setOnClickListener { onSelect(destination) }
        }

        val navList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
            destinations.forEach { addView(navigationRow(it)) }
        }
        val overviewInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, dp(10), horizontalPadding, dp(24))
            addView(TextView(this@MainActivity).apply {
                text = "Settings"
                textSize = 30f
                setTextColor(headingColor)
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            })
            addView(TextView(this@MainActivity).apply {
                text = "Choose a section"
                textSize = 14f
                setTextColor(mutedColor)
                setPadding(0, dp(2), 0, dp(18))
            })
            if (!wide) addView(navList)
        }
        val overviewScroll = ScrollView(this).apply {
            addView(overviewInner); setBackgroundColor(bgColor); isFillViewport = true
        }
        val navScroll = ScrollView(this).apply {
            if (wide) addView(navList); setBackgroundColor(bgColor)
        }

        lateinit var titleView: TextView
        lateinit var backButton: TextView
        val detailContent = FrameLayout(this)
        val detailScroll = ScrollView(this).apply {
            addView(detailContent); setBackgroundColor(bgColor); isFillViewport = true
        }
        fun showDestination(destination: Destination) {
            settingsBackToOverview = !wide
            titleView.text = destination.title
            detailContent.removeAllViews()
            detailContent.addView(destination.pane)
            backButton.visibility = if (wide) View.GONE else View.VISIBLE
            overviewScroll.visibility = View.GONE
            navScroll.visibility = if (wide) View.VISIBLE else View.GONE
            detailScroll.visibility = View.VISIBLE
            navRows.forEach { (name, row) ->
                row.background = stateBackground(
                    if (name == destination.title) selectedNavColor else cardColor,
                    pressedColor, dp(12)
                )
            }
        }
        fun showOverview() {
            settingsBackToOverview = false
            titleView.text = "DroidIME"
            overviewScroll.visibility = View.VISIBLE
            navScroll.visibility = if (wide) View.VISIBLE else View.GONE
            detailScroll.visibility = View.GONE
            backButton.visibility = View.GONE
            navRows.forEach { (_, row) ->
                row.background = stateBackground(cardColor, pressedColor, dp(12))
            }
        }
        settingsGoOverview = { showOverview() }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(horizontalPadding, dp(12), horizontalPadding, dp(12))
            setBackgroundColor(bgColor)
        }
        titleView = TextView(this).apply {
            text = "DroidIME"
            textSize = 20f
            setTextColor(headingColor)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        backButton = TextView(this).apply {
            text = "‹"
            textSize = 28f
            setTextColor(headingColor)
            setPadding(0, 0, dp(14), 0)
            contentDescription = "Back to settings overview"
            visibility = View.GONE
            setOnClickListener { showOverview() }
        }
        topBar.addView(backButton, LinearLayout.LayoutParams(-2, -2, 0f))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))

        val contentArea = FrameLayout(this).apply {
            if (wide) {
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(navScroll, LinearLayout.LayoutParams(dp(280), -1))
                    addView(detailScroll, LinearLayout.LayoutParams(0, -1, 1f))
                })
            } else {
                addView(overviewScroll)
                addView(detailScroll)
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            addView(topBar)
            addView(contentArea, LinearLayout.LayoutParams(-1, 0, 1f))
            setOnApplyWindowInsetsListener { view, insets ->
                view.setPadding(
                    0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom
                )
                insets
            }
        }
        setContentView(root)
        root.requestApplyInsets()

        onSelect = { destination -> showDestination(destination) }
        if (wide) showDestination(destinations[0]) else showOverview()

        // A token can be handed to the app instead of typed into it: an install
        // with no keyboard, a paste an automation cannot deliver, a phone whose
        // IME drops injected characters. The file is read once, saved encrypted,
        // and removed; nothing about it stays on disk in the clear.
        window.decorView.post { importTokenIfAsked(intent) }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        importTokenIfAsked(intent)
    }

    /**
     * `am start … -e import_token true [-e provision true]` hands this app the
     * CF_TOKEN from `files/cf_token`, which root can write without a keyboard.
     *
     * The extra is a path, not a token: a credential on a command line is a
     * credential in every process listing and in the shell history.
     */
    private fun importTokenIfAsked(intent: Intent?) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_IMPORT_TUNNEL, false)) {
            intent.removeExtra(EXTRA_IMPORT_TUNNEL)
            importTunnelToken()
        }
        if (!intent.getBooleanExtra(EXTRA_IMPORT_TOKEN, false)) return
        intent.removeExtra(EXTRA_IMPORT_TOKEN)
        val file = File(filesDir, TOKEN_FILE)
        executor.execute {
            val token = try {
                if (file.isFile) file.readText().trim() else ""
            } catch (error: Throwable) {
                Log.w("DroidIME", "import_token: cannot read " + file, error)
                ""
            }
            runOnUiThread {
                if (token.isBlank()) {
                    Toast.makeText(this, "No token file to import", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                try {
                    CloudflareApiTokenStore.save(this, token)
                    file.delete()
                    refreshRemoteStatus()
                    Toast.makeText(this, "CF_TOKEN imported", Toast.LENGTH_SHORT).show()
                    if (intent.getBooleanExtra(EXTRA_PROVISION, false)) {
                        provisionNamedTunnel(DeviceEndpoint.getOrCreateName(this))
                    }
                } catch (error: Throwable) {
                    Toast.makeText(this, error.message ?: "Unable to save CF_TOKEN", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::setupStatus.isInitialized) refreshSetupStatus()
        remoteStatusHandler.removeCallbacks(remoteStatusPoll)
        remoteStatusHandler.post(remoteStatusPoll)
    }

    override fun onPause() {
        remoteStatusHandler.removeCallbacks(remoteStatusPoll)
        super.onPause()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (settingsBackToOverview) settingsGoOverview?.invoke() else super.onBackPressed()
    }

    private fun requestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                remoteMcpStatus.text = "Shizuku is not running. Start Shizuku first."
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                remoteMcpStatus.text = "Shizuku authorized"
            } else {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST)
                remoteMcpStatus.text = "Waiting for Shizuku authorization…"
            }
        } catch (error: Throwable) {
            remoteMcpStatus.text = error.message ?: "Shizuku unavailable"
        }
    }

    private fun toggleMcpServer() {
        if (McpService.isRunning) {
            stopService(Intent(this, CloudflareTunnelService::class.java))
            stopService(Intent(this, McpService::class.java))
            refreshRemoteStatus()
            return
        }
        try {
            if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                requestShizuku()
                return
            }
            val intent = Intent(this, McpService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            remoteMcpStatus.text = "Starting MCP Server…"
        } catch (error: Throwable) {
            remoteMcpStatus.text = error.message ?: "Unable to start MCP Server"
        }
    }

    private fun toggleNamedTunnel() {
        if (CloudflareTunnelService.isRunning || CloudflareTunnelService.isStarting || remotePrefs.getBoolean("tunnel_running", false)) {
            stopService(Intent(this, CloudflareTunnelService::class.java))
            refreshRemoteStatus()
            return
        }
        try {
            val deviceName = DeviceEndpoint.getOrCreateName(this)
            if (!DeviceEndpoint.isValid(deviceName)) {
                Toast.makeText(this, "Enter a valid device name first", Toast.LENGTH_LONG).show()
                return
            }
            val savedTunnelToken = TunnelTokenStore.read(this)
            val apiTokenAvailable = !CloudflareApiTokenStore.read(this).isNullOrBlank()
            val provisionedName = remotePrefs.getString("tunnel_token_device_name", null)
            val managedTunnelId = remotePrefs.getString("cf_tunnel_id", null)
            val managedTunnelName = remotePrefs.getString("cf_tunnel_device_name", null)
            val isApiManaged = !managedTunnelId.isNullOrBlank() &&
                managedTunnelName == deviceName && provisionedName == deviceName
            val needsProvisioning = savedTunnelToken.isNullOrBlank() ||
                (apiTokenAvailable && !isApiManaged) ||
                (provisionedName != null && provisionedName != deviceName)
            if (needsProvisioning) {
                if (!apiTokenAvailable) {
                    Toast.makeText(this, "Save CF_TOKEN to provision the Named Tunnel automatically", Toast.LENGTH_LONG).show()
                    return
                }
                provisionNamedTunnel(deviceName)
                return
            }
            startNamedTunnelService()
        } catch (error: Throwable) {
            remoteTunnelStatus.text = error.message ?: "Unable to start Named Tunnel"
        }
    }

    /**
     * Saves the tunnel's own credential from `files/tunnel_token` and runs it.
     *
     * Provisioning — the tunnel, its DNS record, its ingress and the registry
     * entry — is something a machine with a Cloudflare API token does; what a
     * phone needs to *run* is the tunnel token alone. Handing that over lets a
     * phone that cannot hold a working CF_TOKEN still serve its MCP endpoint,
     * which is the part that has to survive a reboot.
     */
    private fun importTunnelToken() {
        val file = File(filesDir, TUNNEL_FILE)
        executor.execute {
            val token = try {
                if (file.isFile) file.readText().trim() else ""
            } catch (error: Throwable) {
                Log.w("DroidIME", "import_tunnel: cannot read " + file, error)
                ""
            }
            if (token.isBlank()) return@execute
            TunnelTokenStore.save(this, token)
            file.delete()
            val deviceName = DeviceEndpoint.getOrCreateName(this)
            remotePrefs.edit()
                .putString("device_name", deviceName)
                .putString("tunnel_token_device_name", deviceName)
                .remove("tunnel_error")
                .apply()
            runOnUiThread {
                refreshRemoteStatus()
                startNamedTunnelService()
            }
        }
    }

    private fun requestScreenShare() {
        val intent = ScreenStreamer.consentIntent(this)
        if (intent == null) {
            Toast.makeText(this, "This phone has no screen sharing", Toast.LENGTH_LONG).show()
            return
        }
        startActivityForResult(intent, SCREEN_SHARE_REQUEST)
    }

    private fun showLiveState() {
        val status = remoteLiveStatus ?: return
        status.text = if (ScreenStreamer.isRunning()) {
            "Live screen shared · the picture moves"
        } else {
            "Live screen not shared · about one frame a second"
        }
    }

    private fun provisionNamedTunnel(deviceName: String) {
        val apiToken = try {
            CloudflareApiTokenStore.read(this)
        } catch (error: Throwable) {
            remoteTunnelStatus.text = error.message ?: "Unable to read CF_TOKEN"
            return
        }
        if (apiToken.isNullOrBlank()) {
            Toast.makeText(this, "Save CF_TOKEN first", Toast.LENGTH_LONG).show()
            return
        }
        remoteTunnelToggle.isEnabled = false
        remoteTunnelStatus.text = "Provisioning Cloudflare Named Tunnel…"
        remotePrefs.edit().remove("tunnel_error").putString("tunnel_status", "Provisioning Cloudflare Named Tunnel…").apply()
        executor.execute {
            try {
                val result = CloudflareProvisioner.provision(this, apiToken, deviceName)
                TunnelTokenStore.save(this, result.tunnelToken)
                remotePrefs.edit()
                    .putString("device_name", deviceName)
                    .putString("tunnel_token_device_name", deviceName)
                    .putString("tunnel_status", "Cloudflare resources configured")
                    .remove("tunnel_error")
                    .apply()
                runOnUiThread {
                    remoteTunnelToggle.isEnabled = true
                    remoteTunnelStatus.text = "Cloudflare resources configured: " + result.hostname
                    refreshRemoteStatus()
                    startNamedTunnelService()
                }
            } catch (error: Throwable) {
                val message = error.message ?: "Cloudflare provisioning failed"
                remotePrefs.edit().putString("tunnel_error", message).putString("tunnel_status", message).apply()
                runOnUiThread {
                    remoteTunnelToggle.isEnabled = true
                    remoteTunnelStatus.text = message
                    refreshRemoteStatus()
                }
            }
        }
    }

    private fun startNamedTunnelService() {
        try {
            if (!McpService.isRunning) {
                if (!Shizuku.pingBinder() || Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    remoteTunnelStatus.text = "Cloudflare configured. Authorize Shizuku to start MCP."
                    requestShizuku()
                    return
                }
                val mcp = Intent(this, McpService::class.java)
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(mcp) else startService(mcp)
            }
            val tunnel = Intent(this, CloudflareTunnelService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(tunnel) else startService(tunnel)
            remoteTunnelStatus.text = "Starting Named Tunnel…"
        } catch (error: Throwable) {
            remoteTunnelStatus.text = error.message ?: "Unable to start Named Tunnel"
        }
    }

    private fun refreshRemoteStatus() {
        if (!::remoteMcpStatus.isInitialized) return
        val prefs = remotePrefs
        val mcpRunning = McpService.isRunning
        val mcpPort = CloudflareTunnelConfig.localPort(this)
        remoteMcpStatus.text = "MCP Server: " + if (mcpRunning) "Running · 0.0.0.0:$mcpPort" else "Stopped"
        val tunnelRunning = CloudflareTunnelService.isRunning
        val savedStatus = prefs.getString("tunnel_status", null)
        val savedError = prefs.getString("tunnel_error", null)
        remoteTunnelStatus.text = "Named Tunnel: " + when {
            tunnelRunning -> CloudflareTunnelService.status
            savedError != null -> savedError
            savedStatus != null && savedStatus != "Stopped" -> savedStatus
            else -> "Stopped"
        }
        val deviceName = DeviceEndpoint.getOrCreateName(this)
        val url = CloudflareTunnelService.tunnelUrl ?: DeviceEndpoint.endpoint(deviceName)
        remoteEndpoint.text = "Endpoint: $url"
        val apiTokenSaved = try { !CloudflareApiTokenStore.read(this).isNullOrBlank() } catch (_: Throwable) { false }
        val tunnelTokenSaved = try { !TunnelTokenStore.read(this).isNullOrBlank() } catch (_: Throwable) { false }
        tokenSavedStatus.text = when {
            apiTokenSaved && tunnelTokenSaved -> "CF_TOKEN and Tunnel token saved encrypted on this device"
            apiTokenSaved -> "CF_TOKEN saved encrypted on this device"
            tunnelTokenSaved -> "Tunnel token saved encrypted · CF_TOKEN not configured"
            else -> "No Cloudflare credentials saved"
        }
        remoteMcpToggle.text = if (mcpRunning) "Stop MCP Server" else "Start MCP Server"
        remoteTunnelToggle.text = if (tunnelRunning || CloudflareTunnelService.isStarting) "Stop Named Tunnel" else "Start Named Tunnel"
        if (::geminiKeyStatus.isInitialized) {
            val geminiKeySaved = try { !GeminiKeyStore.read(this).isNullOrBlank() } catch (_: Throwable) { false }
            geminiKeyStatus.text =
                if (geminiKeySaved) "Gemini API key saved encrypted on this device"
                else "No Gemini API key saved"
        }
        if (::gameStatus.isInitialized && ::gameStartButton.isInitialized) {
            val agent = gameAgent
            val gameRunning = agent?.isRunning() == true
            gameStatus.text = "Game agent: " + (agent?.status() ?: "Stopped")
            gameStartButton.text = if (gameRunning) "Stop game agent" else "Start game agent"
        }
        if (::webhookField.isInitialized) updateWebhookButtons()
    }

    private fun updateWebhookButtons() {
        val configured = webhookField.text.toString().trim().isNotBlank()
        val endpointAvailable = (CloudflareTunnelService.tunnelUrl
            ?: remotePrefs.getString("tunnel_url", "")).orEmpty().isNotBlank()
        sendWebhookButton.isEnabled = configured && endpointAvailable
        copyCurlButton.isEnabled = configured && endpointAvailable
    }

    private fun currentMcpEndpoint(): String =
        (CloudflareTunnelService.tunnelUrl ?: DeviceEndpoint.endpoint(DeviceEndpoint.getOrCreateName(this))).trim()

    private fun sendMcpUrlToWebhook() {
        val webhook = webhookField.text.toString().trim()
        remotePrefs.edit().putString("webhook_url", webhook).apply()
        val endpoint = currentMcpEndpoint()
        if (!webhook.startsWith("https://", ignoreCase = true)) {
            webhookStatus.text = "Webhook must use HTTPS"
            updateWebhookButtons()
            return
        }
        if (!CloudflareTunnelService.isRunning) {
            webhookStatus.text = "Start Named Tunnel first"
            updateWebhookButtons()
            return
        }
        sendWebhookButton.isEnabled = false
        copyCurlButton.isEnabled = false
        webhookStatus.text = "Sending MCP URL…"
        val payload = JSONObject().put("url", endpoint).toString()
        executor.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = URL(webhook).openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = 10000
                connection.readTimeout = 15000
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Accept", "application/json, text/plain, */*")
                connection.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
                val code = connection.responseCode
                runOnUiThread {
                    webhookStatus.text = if (code in 200..299) "Webhook sent (HTTP $code)" else "Webhook failed (HTTP $code)"
                    updateWebhookButtons()
                }
            } catch (error: Throwable) {
                runOnUiThread {
                    webhookStatus.text = "Webhook failed: ${error.message ?: "network error"}"
                    updateWebhookButtons()
                }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun copyWebhookCurl() {
        val webhook = webhookField.text.toString().trim()
        val endpoint = currentMcpEndpoint()
        if (!webhook.startsWith("https://", ignoreCase = true) || endpoint.isBlank()) {
            webhookStatus.text = "Webhook and MCP URL are required"
            return
        }
        val payload = JSONObject().put("url", endpoint).toString()
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        val command = "curl -X POST ${quote(webhook)} -H ${quote("Content-Type: application/json")} --data ${quote(payload)}"
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("DroidIME cURL", command))
        webhookStatus.text = "cURL command copied"
    }

    private fun searchDictionary(rawQuery: String, output: TextView) {
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            output.text = "Enter a word to search."
            return
        }
        output.text = "Searching dictionary…"
        executor.execute {
            try {
                val matches = ArrayList<String>()
                var thaiCount = 0
                var englishCount = 0
                var personalCount = 0
                var thaiExact = false
                var englishExact = false
                var personalExact = false

                fun scanAsset(name: String, isThai: Boolean) {
                    assets.open(name).bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            val tab = line.indexOf(9.toChar())
                            if (tab <= 0) return@forEach
                            val word = line.substring(0, tab)
                            val normalized = if (isThai) word else word.lowercase()
                            val needle = if (isThai) query else query.lowercase()
                            if (normalized == needle) {
                                if (isThai) thaiExact = true else englishExact = true
                            }
                            if (normalized.contains(needle)) {
                                if (isThai) thaiCount++ else englishCount++
                                if (matches.size < 60) matches.add("$word  ·  ${if (isThai) "Thai" else "English"}")
                            }
                        }
                    }
                }

                scanAsset("words_th.txt", true)
                scanAsset("words_en.txt", false)

                val personal = preferences.getString("user_dict", "").orEmpty()
                for (line in personal.lineSequence()) {
                    val tab = line.indexOf(9.toChar())
                    if (tab <= 0) continue
                    val word = line.substring(0, tab)
                    if (word.contains(query, ignoreCase = true)) {
                        personalCount++
                        if (word.equals(query, ignoreCase = true)) personalExact = true
                        if (matches.size < 60) matches.add("$word  ·  Personal")
                    }
                }

                val summary = buildString {
                    append("Exact match: ")
                    append(if (thaiExact || englishExact || personalExact) "FOUND" else "NOT FOUND")
                    append("\nThai: $thaiCount  ·  English: $englishCount  ·  Personal: $personalCount")
                    if (matches.isNotEmpty()) {
                        append("\n\nMatches")
                        matches.forEach { append("\n• ").append(it) }
                        val total = thaiCount + englishCount + personalCount
                        if (total > matches.size) append("\n…and ${total - matches.size} more")
                    } else {
                        append("\n\nNo matching words in the dictionaries.")
                    }
                }
                runOnUiThread {
                    if (!destroyed) output.text = summary
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (!destroyed) output.text = "Dictionary search failed: ${error.message ?: "unknown error"}"
                }
            }
        }
    }

    private fun showCrashLog() {
        val file = java.io.File(filesDir, "crash.log")
        val log = if (file.exists()) file.readText() else "No crash log has been recorded."
        AlertDialog.Builder(this)
            .setTitle("Crash log")
            .setMessage(log.takeLast(14000))
            .setPositiveButton("Copy full log") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("DroidIME crash log", log))
                android.widget.Toast.makeText(this, "Crash log copied", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun refreshSetupStatus() {
        val component = ComponentName(this, DroidImeService::class.java)
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        // Stored IME ids use the short "pkg/.Class" form; compare as ComponentName so both
        // the short and fully-qualified spellings match.
        val enabled = manager.enabledInputMethodList.any {
            ComponentName.unflattenFromString(it.id) == component
        }
        val selected = ComponentName.unflattenFromString(
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        ) == component
        setupStatus.text = when {
            selected -> "DroidIME is enabled and selected."
            enabled -> "DroidIME is enabled. Select it as the current keyboard."
            else -> "DroidIME is not enabled yet."
        }
        setupStatus.setTextColor(if (selected) okColor else bodyColor)
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(16))
        background = rounded(cardColor, dp(16))
        elevation = dp(1).toFloat()
    }

    // Flat settings section: a heading plus list rows, not a card per control.
    private fun settingsSection() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), dp(6), dp(2), dp(6))
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(dividerColor)
        layoutParams = LinearLayout.LayoutParams(-1, 1)
    }

    private fun stateBackground(base: Int, pressed: Int, radius: Int) =
        android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rounded(pressed, radius))
            addState(intArrayOf(), rounded(base, radius))
        }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 15f
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setTextColor(sectionColor)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    private fun actionButton(value: String, action: () -> Unit) = TextView(this).apply {
        text = value
        textSize = 15f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(if (dark) Color.rgb(130, 170, 255) else Color.rgb(49, 91, 190))
        setPadding(dp(16), dp(13), dp(16), dp(13))
        background = stateBackground(cardColor, pressedColor, dp(10))
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(4)
        }
    }

    private fun switchRow(label: String, toggle: Switch) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(16), dp(8), dp(12), dp(8))
        background = stateBackground(cardColor, pressedColor, dp(10))
        isClickable = true
        contentDescription = label
        addView(TextView(this@MainActivity).apply {
            text = label
            textSize = 15f
            setTextColor(headingColor)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(toggle, LinearLayout.LayoutParams(-2, -2))
        setOnClickListener { toggle.toggle() }
    }

    private fun prefSwitch(label: String, key: String, default: Boolean): View {
        val toggle = Switch(this).apply {
            isChecked = preferences.getBoolean(key, default)
            contentDescription = label
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(key, checked).apply()
            }
        }
        return switchRow(label, toggle)
    }

    private fun sectionParams() = LinearLayout.LayoutParams(
        if (settingsContentWidth > 0) settingsContentWidth
        else SettingsLayout.contentWidthPx(resources.displayMetrics.widthPixels, resources.displayMetrics.density),
        -2
    ).apply {
        bottomMargin = dp(13)
    }

    private fun requestOverlayPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return

        if (android.provider.Settings.canDrawOverlays(this)) {
            android.widget.Toast.makeText(
                this,
                "Already allowed",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }

        startActivity(
            android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + packageName)
            )
        )
    }

    private fun roundedButton(label: String, onClick: () -> Unit) = android.widget.Button(this).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun checkForUpdate() {
        updateButton.isEnabled = false
        status.text = getString(R.string.update_checking)

        executor.execute {
            try {
                val connection = (URL("https://api.github.com/repos/Tulipskun/droidime/releases/latest").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "DroidIME-Android")
                }
                val response = connection.inputStream.bufferedReader().use { it.readText() }
                connection.disconnect()

                val release = JSONObject(response)
                val notes = release.optString("body")
                val version = Regex("versionCode\\s*[=:]?\\s*(\\d+)").find(notes)?.groupValues?.get(1)?.toIntOrNull()
                    ?: throw IllegalStateException(getString(R.string.update_version_missing))
                val assets = release.getJSONArray("assets")
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name") == "DroidIME.apk") {
                        apkUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                val downloadUrl = apkUrl ?: throw IllegalStateException(getString(R.string.update_apk_missing))

                runOnUiThread {
                    updateButton.isEnabled = true
                    if (version <= BuildConfig.VERSION_CODE) {
                        status.text = getString(R.string.update_latest)
                    } else {
                        status.text = getString(R.string.update_available, version)
                        installUpdate(downloadUrl)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    updateButton.isEnabled = true
                    status.text = error.message ?: getString(R.string.update_check_failed)
                }
            }
        }
    }

    private fun installUpdate(downloadUrl: String) {
        if (downloading) return
        downloading = true
        downloadProgress.visibility = View.VISIBLE
        downloadProgress.isIndeterminate = true
        updateButton.isEnabled = false
        status.text = "Connecting…"

        // The system DownloadManager can sit at "0 B" forever on some phones (data saver, battery
        // optimisation, a wedged download service), so the app downloads the APK itself: real
        // timeouts, real progress, and a few automatic retries.
        executor.execute {
            val dir = java.io.File(cacheDir, UPDATE_DIR).apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val target = java.io.File(dir, UPDATE_FILE)
            val part = java.io.File(dir, UPDATE_FILE + ".part")
            var failure = "unknown error"
            var done = false
            for (attempt in 1..MAX_ATTEMPTS) {
                if (destroyed) return@execute
                try {
                    downloadTo(downloadUrl, part, attempt)
                    done = true
                    break
                } catch (error: Exception) {
                    failure = error.message ?: error.javaClass.simpleName
                    if (attempt < MAX_ATTEMPTS) {
                        ui { status.text = "Download failed ($failure), retrying ${attempt + 1}/$MAX_ATTEMPTS…" }
                        Thread.sleep(1500)
                    }
                }
            }
            if (!done) {
                part.delete()
                finishDownload("Download failed: $failure")
                return@execute
            }
            target.delete()
            if (!part.renameTo(target)) {
                finishDownload("Download failed: could not save the file")
                return@execute
            }
            // Refuse anything that is not a newer build of this app before offering to install it.
            @Suppress("DEPRECATION")
            val info = packageManager.getPackageArchiveInfo(target.path, 0)
            @Suppress("DEPRECATION")
            val code = info?.versionCode ?: -1
            if (info == null || info.packageName != packageName || code <= BuildConfig.VERSION_CODE) {
                target.delete()
                finishDownload("Downloaded file is not a newer DroidIME build")
                return@execute
            }
            ui {
                downloading = false
                downloadProgress.visibility = View.GONE
                status.text = "Installing update via Shizuku…"
            }
            try {
                ShizukuBridge(applicationContext, remotePrefs).installApk(target)
                ui {
                    updateButton.isEnabled = true
                    status.text = "Update installed"
                }
            } catch (error: Throwable) {
                ui {
                    updateButton.isEnabled = true
                    status.text = "Shizuku update failed: " +
                        (error.message ?: error.javaClass.simpleName)
                }
            }
        }
    }

    private fun ui(block: () -> Unit) {
        if (destroyed) return
        runOnUiThread { if (!destroyed && !isFinishing) block() }
    }

    private fun finishDownload(message: String) = ui {
        downloading = false
        downloadProgress.visibility = View.GONE
        updateButton.isEnabled = true
        status.text = message
    }

    private fun downloadTo(url: String, out: java.io.File, attempt: Int) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 20000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DroidIME-Android")
            setRequestProperty("Accept", "application/octet-stream")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = connection.responseCode
            if (code != 200) throw java.io.IOException("HTTP $code")
            val total = connection.contentLengthLong
            ui {
                downloadProgress.isIndeterminate = total <= 0L
                status.text = if (attempt > 1) "Downloading update (attempt $attempt)…" else "Downloading update…"
            }
            var downloaded = 0L
            var lastUi = 0L
            connection.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        if (destroyed) throw java.io.IOException("cancelled")
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastUi > 200) {
                            lastUi = now
                            val soFar = downloaded
                            ui {
                                if (total > 0L) {
                                    val percent = ((soFar * 100L) / total).toInt().coerceIn(0, 100)
                                    downloadProgress.progress = percent
                                    status.text = "Downloading update: $percent% · ${formatBytes(soFar)} / ${formatBytes(total)}"
                                } else {
                                    status.text = "Downloading update · ${formatBytes(soFar)}"
                                }
                            }
                        }
                    }
                }
            }
            if (total > 0L && downloaded != total) {
                throw java.io.IOException("incomplete download (${formatBytes(downloaded)} of ${formatBytes(total)})")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        if (bytes < 1024L * 1024L) return String.format("%.1f KB", bytes / 1024.0)
        return String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    }

    companion object {
        private const val UPDATE_DIR = "updates"
        private const val UPDATE_FILE = "DroidIME-update.apk"
        private const val MAX_ATTEMPTS = 3
        private const val SHIZUKU_PERMISSION_REQUEST = 2001

        /** `-e import_token true`: save the CF_TOKEN held in `files/cf_token`. */
        const val EXTRA_IMPORT_TOKEN = "import_token"

        /** `-e provision true`: and provision the Named Tunnel with it. */
        const val EXTRA_PROVISION = "provision"

        /** `-e import_tunnel true`: save the tunnel's own token from `files/tunnel_token`. */
        const val EXTRA_IMPORT_TUNNEL = "import_tunnel"

        private const val TOKEN_FILE = "cf_token"
        private const val SCREEN_SHARE_REQUEST = 4802
        private const val TUNNEL_FILE = "tunnel_token"
    }

    private fun exportTouchHistory() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "droidime-touch-history.json")
        }
        startActivityForResult(intent, 4801)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SCREEN_SHARE_REQUEST) {
            if (!ScreenStreamer.accepted(resultCode) || data == null) {
                Toast.makeText(this, "Screen sharing was refused", Toast.LENGTH_SHORT).show()
                showLiveState()
                return
            }
            ScreenShareService.start(this, resultCode, data)
            window.decorView.postDelayed({ showLiveState() }, 1200)
            return
        }
        if (requestCode != 4801 || resultCode != RESULT_OK || data?.data == null) return
        try {
            val events = org.json.JSONArray()
            preferences.getString("touch_history", "").orEmpty().lineSequence()
                .filter { it.isNotBlank() }
                .forEach { events.put(org.json.JSONObject(it)) }
            val export = org.json.JSONObject()
                .put("format", "droidime-touch-history")
                .put("version", 1)
                .put("exported_at", System.currentTimeMillis())
                .put("coordinate_system", "normalized_keyboard_xy_0_to_1")
                .put("events", events)
            contentResolver.openOutputStream(data.data!!)?.bufferedWriter()?.use { it.write(export.toString(2)) }
            status.text = "Touch data exported: ${events.length()} events"
        } catch (error: Exception) {
            status.text = "Export failed: ${error.message ?: "unknown error"}"
        }
    }

    override fun onDestroy() {
        destroyed = true
        gameAgent?.stop()
        gameAgent = null
        remoteStatusHandler.removeCallbacksAndMessages(null)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        executor.shutdownNow()
        super.onDestroy()
    }
}
