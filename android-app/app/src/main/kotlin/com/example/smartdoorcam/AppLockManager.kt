package com.example.smartdoorcam

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Immutable
data class AppLockSettings(
    val enabled: Boolean = false,
    val hasPin: Boolean = false,
    val biometricEnabled: Boolean = true,
    val timeoutSeconds: Int = 60,
    val privacyScreenSecure: Boolean = false,
    val requireAuthForDoorOpen: Boolean = false,
    val requireAuthForSecrets: Boolean = true
)

/**
 * Hardware-friendly App Privacy Lock & Recents Protection Manager:
 * - Stores ONLY a PBKDF2-HMAC-SHA256 (120,000 iterations) salted digest — zero plaintext PINs.
 * - Constant-time verification + brute-force lockout (5 attempts -> 30s cooldown).
 * - Native Android BiometricPrompt (API 28+) with seamless PIN fallback on all API 26+ devices.
 * - Controls FLAG_SECURE privacy screen & sensitive action re-authentication.
 */
object AppLockManager {
    private const val PREF = "smart_door_applock_prefs"
    private const val KEY_ENABLED = "lock_enabled"
    private const val KEY_PIN_SALT = "pin_salt_b64"
    private const val KEY_PIN_HASH = "pin_hash_b64"
    private const val KEY_PIN_LEN = "pin_len"
    private const val KEY_BIOMETRIC = "lock_biometric"
    private const val KEY_TIMEOUT_SEC = "lock_timeout_sec"
    private const val KEY_PRIVACY_SECURE = "privacy_screen_secure"
    private const val KEY_AUTH_DOOR = "require_auth_door"
    private const val KEY_AUTH_SECRETS = "require_auth_secrets"
    private const val PBKDF2_ITERS = 120_000

    private val _settings = MutableStateFlow(AppLockSettings())
    val settings: StateFlow<AppLockSettings> = _settings.asStateFlow()

    private val _isLocked = MutableStateFlow(false)
    val isLocked: StateFlow<Boolean> = _isLocked.asStateFlow()

    @Volatile
    private var initialized = false

    @Volatile
    private var backgroundedMonoMs = 0L

    @Volatile
    private var failedAttempts = 0

    @Volatile
    private var lockoutUntilMonoMs = 0L

    @Volatile
    private var storedPinLen = 4

    fun init(ctx: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            val hasPin = !sp.getString(KEY_PIN_HASH, null).isNullOrBlank()
            val enabled = sp.getBoolean(KEY_ENABLED, false) && hasPin
            storedPinLen = sp.getInt(KEY_PIN_LEN, 4).coerceIn(4, 8)
            _settings.value = AppLockSettings(
                enabled = enabled,
                hasPin = hasPin,
                biometricEnabled = sp.getBoolean(KEY_BIOMETRIC, true),
                timeoutSeconds = sp.getInt(KEY_TIMEOUT_SEC, 60),
                privacyScreenSecure = sp.getBoolean(KEY_PRIVACY_SECURE, false),
                requireAuthForDoorOpen = sp.getBoolean(KEY_AUTH_DOOR, false),
                requireAuthForSecrets = sp.getBoolean(KEY_AUTH_SECRETS, true)
            )
            _isLocked.value = enabled
            initialized = true
        }
    }

    fun expectedPinLength(): Int = storedPinLen.coerceIn(4, 8)

    fun lockoutRemainingSec(): Int {
        val rem = lockoutUntilMonoMs - SystemClock.elapsedRealtime()
        return if (rem > 0L) ((rem + 999L) / 1000L).toInt() else 0
    }

    fun lockNow() {
        if (_settings.value.enabled && _settings.value.hasPin) {
            _isLocked.value = true
        }
    }

    fun unlockNow() {
        failedAttempts = 0
        lockoutUntilMonoMs = 0L
        _isLocked.value = false
    }

    fun onAppBackgrounded() {
        backgroundedMonoMs = SystemClock.elapsedRealtime()
        if (_settings.value.enabled && _settings.value.timeoutSeconds <= 0) {
            _isLocked.value = true
        }
    }

    fun onAppForegrounded(ctx: Context) {
        init(ctx)
        val st = _settings.value
        if (!st.enabled || !st.hasPin) return
        val bgAt = backgroundedMonoMs
        if (bgAt <= 0L) return
        val elapsedMs = SystemClock.elapsedRealtime() - bgAt
        if (elapsedMs >= st.timeoutSeconds.coerceAtLeast(0) * 1000L) {
            _isLocked.value = true
        }
    }

    fun setPinAndEnable(ctx: Context, pin: String): Boolean {
        val clean = pin.trim()
        if (clean.length !in 4..8 || !clean.all { it.isDigit() }) return false
        val salt = SecurityCrypto.randomBytes(16)
        val keySpec = SecurityCrypto.derivePinKey(clean, salt, PBKDF2_ITERS)
        val digest = keySpec.encoded
        val saltB64 = Base64.encodeToString(salt, Base64.NO_WRAP)
        val hashB64 = Base64.encodeToString(digest, Base64.NO_WRAP)
        digest.fill(0)

        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.edit()
            .putString(KEY_PIN_SALT, saltB64)
            .putString(KEY_PIN_HASH, hashB64)
            .putInt(KEY_PIN_LEN, clean.length)
            .putBoolean(KEY_ENABLED, true)
            .apply()
        storedPinLen = clean.length
        failedAttempts = 0
        lockoutUntilMonoMs = 0L
        _settings.update { it.copy(enabled = true, hasPin = true) }
        _isLocked.value = false
        return true
    }

    fun verifyPin(ctx: Context, candidate: String): Pair<Boolean, String?> {
        val remLock = lockoutRemainingSec()
        if (remLock > 0) {
            return false to "محاولات خاطئة متعددة — انتظر $remLock ثانية"
        }
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val saltB64 = sp.getString(KEY_PIN_SALT, null) ?: return false to "لم يتم تعيين رمز PIN"
        val hashB64 = sp.getString(KEY_PIN_HASH, null) ?: return false to "لم يتم تعيين رمز PIN"
        val salt = runCatching { Base64.decode(saltB64, Base64.NO_WRAP) }.getOrNull() ?: return false to "تعذر التحقق"
        val expected = runCatching { Base64.decode(hashB64, Base64.NO_WRAP) }.getOrNull() ?: return false to "تعذر التحقق"
        val derived = SecurityCrypto.derivePinKey(candidate.trim(), salt, PBKDF2_ITERS).encoded
        val ok = java.security.MessageDigest.isEqual(derived, expected)
        derived.fill(0)
        return if (ok) {
            failedAttempts = 0
            lockoutUntilMonoMs = 0L
            true to null
        } else {
            failedAttempts++
            if (failedAttempts >= 5) {
                failedAttempts = 0
                lockoutUntilMonoMs = SystemClock.elapsedRealtime() + 30_000L
                false to "تم قفل المحاولة لمدة 30 ثانية للحماية"
            } else {
                false to "رمز PIN غير صحيح (${5 - failedAttempts} محاولات متبقية)"
            }
        }
    }

    fun disableAppLock(ctx: Context) {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.edit().putBoolean(KEY_ENABLED, false).apply()
        _settings.update { it.copy(enabled = false) }
        _isLocked.value = false
    }

    fun updateSettings(ctx: Context, transform: (AppLockSettings) -> AppLockSettings) {
        val next = _settings.updateAndGet(transform)
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        sp.edit()
            .putBoolean(KEY_ENABLED, next.enabled && next.hasPin)
            .putBoolean(KEY_BIOMETRIC, next.biometricEnabled)
            .putInt(KEY_TIMEOUT_SEC, next.timeoutSeconds)
            .putBoolean(KEY_PRIVACY_SECURE, next.privacyScreenSecure)
            .putBoolean(KEY_AUTH_DOOR, next.requireAuthForDoorOpen)
            .putBoolean(KEY_AUTH_SECRETS, next.requireAuthForSecrets)
            .apply()
    }

    fun canUseSystemBiometric(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bm = ctx.getSystemService(BiometricManager::class.java) ?: return false
            val res = bm.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            res == BiometricManager.BIOMETRIC_SUCCESS
        } else {
            ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_FINGERPRINT)
        }
    }

    @Suppress("DEPRECATION")
    fun launchBiometricPrompt(
        ctx: Context,
        title: String = "التحقق من الهوية",
        subtitle: String = "استخدم البصمة أو قفل الجهاز للمتابعة",
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            onError("البصمة غير مدعومة — استخدم رمز PIN")
            return
        }
        runCatching {
            val exec = ContextCompat.getMainExecutor(ctx)
            val builder = BiometricPrompt.Builder(ctx)
                .setTitle(title)
                .setSubtitle(subtitle)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                builder.setNegativeButton("استخدام PIN", exec) { _, _ -> }
            }
            val prompt = builder.build()
            prompt.authenticate(
                CancellationSignal(),
                exec,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        val msg = errString?.toString().orEmpty()
                        if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                            errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED &&
                            msg.isNotBlank()
                        ) {
                            onError(msg)
                        }
                    }
                }
            )
        }.onFailure {
            onError("تعذر فتح التحقق البيومتري — استخدم رمز PIN")
        }
    }
}

/**
 * Fullscreen Privacy Lock Overlay preserving exact WindowsLightPalette / ObsidianDarkPalette & Frame-0 RTL.
 */
@Composable
fun AppLockOverlay(
    onUnlocked: () -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockSettings by AppLockManager.settings.collectAsState()
    val canBiometric = remember(ctx) { AppLockManager.canUseSystemBiometric(ctx) }
    val targetLen = remember { AppLockManager.expectedPinLength() }

    var pinInput by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }

    fun submitPin(candidate: String) {
        if (verifying || candidate.length < 4) return
        verifying = true
        errorMsg = null
        scope.launch {
            val (ok, err) = withContext(Dispatchers.Default) { AppLockManager.verifyPin(ctx, candidate) }
            verifying = false
            if (ok) {
                pinInput = ""
                AppLockManager.unlockNow()
                onUnlocked()
            } else {
                pinInput = ""
                errorMsg = err ?: "رمز PIN غير صحيح"
            }
        }
    }

    LaunchedEffect(canBiometric, lockSettings.biometricEnabled) {
        if (canBiometric && lockSettings.biometricEnabled) {
            delay(180L)
            AppLockManager.launchBiometricPrompt(
                ctx = ctx,
                title = "فتح كاميرا الباب الذكية",
                subtitle = "تحقق بالبصمة للدخول إلى التطبيق",
                onSuccess = {
                    AppLockManager.unlockNow()
                    onUnlocked()
                },
                onError = { errorMsg = it }
            )
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Surface(
            color = p.bg,
            modifier = Modifier.fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Header
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(top = 18.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = p.accentEmerald.copy(alpha = if (p.isDark) 0.18f else 0.12f),
                        border = BorderStroke(1.2.dp, p.accentEmerald.copy(alpha = 0.42f)),
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = AppIcons.Lock,
                                contentDescription = "قفل التطبيق",
                                tint = p.accentEmerald,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                    Text(
                        text = "التطبيق مقفل للحماية",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = p.textMain
                    )
                    Text(
                        text = "أدخل رمز PIN المكون من $targetLen أرقام للمتابعة",
                        fontSize = 12.5.sp,
                        color = p.textMuted,
                        textAlign = TextAlign.Center
                    )
                }

                // PIN Dots & Error feedback
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            repeat(targetLen) { idx ->
                                val filled = idx < pinInput.length
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(if (filled) p.accentEmerald else Color.Transparent)
                                        .border(1.5.dp, if (filled) p.accentEmerald else p.borderStrong, CircleShape)
                                )
                            }
                        }
                    }
                    if (!errorMsg.isNullOrBlank()) {
                        Text(
                            text = errorMsg!!,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.dangerRed,
                            textAlign = TextAlign.Center
                        )
                    } else if (verifying) {
                        Text(
                            text = "جاري التحقق...",
                            fontSize = 12.sp,
                            color = p.accentEmerald,
                            fontWeight = FontWeight.SemiBold
                        )
                    } else {
                        Spacer(Modifier.height(18.dp))
                    }
                }

                // Clean Numeric Keypad (LTR digit order 1-2-3 / 4-5-6 / 7-8-9)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.widthIn(max = 300.dp).fillMaxWidth()
                    ) {
                        val rows = listOf(
                            listOf("1", "2", "3"),
                            listOf("4", "5", "6"),
                            listOf("7", "8", "9")
                        )
                        rows.forEach { r ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally)
                            ) {
                                r.forEach { d ->
                                    Surface(
                                        onClick = {
                                            if (!verifying && pinInput.length < targetLen) {
                                                val next = pinInput + d
                                                pinInput = next
                                                errorMsg = null
                                                if (next.length == targetLen) submitPin(next)
                                            }
                                        },
                                        shape = CircleShape,
                                        color = p.surface,
                                        border = BorderStroke(1.dp, p.border),
                                        modifier = Modifier.size(66.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(d, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                                        }
                                    }
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Biometric trigger or clear button
                            Surface(
                                onClick = {
                                    if (canBiometric && lockSettings.biometricEnabled) {
                                        AppLockManager.launchBiometricPrompt(
                                            ctx = ctx,
                                            onSuccess = {
                                                AppLockManager.unlockNow()
                                                onUnlocked()
                                            },
                                            onError = { errorMsg = it }
                                        )
                                    } else {
                                        pinInput = ""
                                        errorMsg = null
                                    }
                                },
                                shape = CircleShape,
                                color = if (canBiometric && lockSettings.biometricEnabled) {
                                    p.accentEmerald.copy(alpha = 0.14f)
                                } else p.surface2,
                                border = BorderStroke(1.dp, if (canBiometric && lockSettings.biometricEnabled) p.accentEmerald.copy(alpha = 0.45f) else p.border),
                                modifier = Modifier.size(66.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (canBiometric && lockSettings.biometricEnabled) AppIcons.ShieldCheck else AppIcons.Refresh,
                                        contentDescription = if (canBiometric && lockSettings.biometricEnabled) "البصمة" else "مسح الكل",
                                        tint = if (canBiometric && lockSettings.biometricEnabled) p.accentEmerald else p.textMuted,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            Surface(
                                onClick = {
                                    if (!verifying && pinInput.length < targetLen) {
                                        val next = pinInput + "0"
                                        pinInput = next
                                        errorMsg = null
                                        if (next.length == targetLen) submitPin(next)
                                    }
                                },
                                shape = CircleShape,
                                color = p.surface,
                                border = BorderStroke(1.dp, p.border),
                                modifier = Modifier.size(66.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text("0", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                                }
                            }
                            Surface(
                                onClick = {
                                    if (!verifying && pinInput.isNotEmpty()) {
                                        pinInput = pinInput.dropLast(1)
                                    }
                                },
                                shape = CircleShape,
                                color = p.surface2,
                                border = BorderStroke(1.dp, p.border),
                                modifier = Modifier.size(66.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(AppIcons.Close, contentDescription = "حذف رقم", tint = p.textMuted, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Reusable verification dialog (PIN or System Biometric) for protecting sensitive actions
 * (revealing API token, viewing/exporting Cloud credentials, disabling App Lock, or Door Open).
 */
@Composable
fun ReAuthGateDialog(
    title: String,
    subtitle: String,
    onVerified: () -> Unit,
    onDismiss: () -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockSettings by AppLockManager.settings.collectAsState()
    val canBiometric = remember(ctx) { AppLockManager.canUseSystemBiometric(ctx) }
    var pinDraft by remember { mutableStateOf("") }
    var errText by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(canBiometric, lockSettings.biometricEnabled) {
        if (canBiometric && lockSettings.biometricEnabled) {
            delay(120L)
            AppLockManager.launchBiometricPrompt(
                ctx = ctx,
                title = title,
                subtitle = subtitle,
                onSuccess = onVerified,
                onError = { errText = it }
            )
        }
    }

    SmartActionDialog(
        title = title,
        icon = AppIcons.Lock,
        iconTint = p.accentEmerald,
        confirmColor = p.activePill,
        confirmContentColor = p.activePillText,
        confirmEnabled = pinDraft.length >= 4,
        confirmBusy = busy,
        confirmLabel = if (busy) "جاري التحقق..." else "تأكيد",
        bodyText = subtitle,
        onDismiss = { if (!busy) onDismiss() },
        onConfirm = {
            if (busy) return@SmartActionDialog
            busy = true
            errText = null
            scope.launch {
                val (ok, err) = withContext(Dispatchers.Default) { AppLockManager.verifyPin(ctx, pinDraft) }
                busy = false
                if (ok) onVerified()
                else errText = err ?: "رمز PIN غير صحيح"
            }
        }
    ) {
        OutlinedTextField(
            value = pinDraft,
            onValueChange = { if (it.length <= 8 && it.all(Char::isDigit)) { pinDraft = it; errText = null } },
            label = { Text("رمز PIN") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        if (!errText.isNullOrBlank()) {
            Text(errText!!, fontSize = 11.5.sp, color = p.dangerRed, fontWeight = FontWeight.SemiBold)
        }
        if (canBiometric && lockSettings.biometricEnabled) {
            OutlinedButton(
                onClick = {
                    AppLockManager.launchBiometricPrompt(
                        ctx = ctx,
                        title = title,
                        subtitle = subtitle,
                        onSuccess = onVerified,
                        onError = { errText = it }
                    )
                },
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth().height(38.dp)
            ) {
                Icon(AppIcons.ShieldCheck, contentDescription = null, tint = p.accentEmerald, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("التحقق بالبصمة", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
            }
        }
    }
}

/**
 * Settings Card for App Lock (Biometric / PIN), Auto-Lock Timeout, and FLAG_SECURE Privacy Screen.
 */
@Composable
fun AppLockSettingsCard(
    onToast: (String) -> Unit
) {
    val p = LocalAppPalette.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockState by AppLockManager.settings.collectAsState()
    var canBiometric by remember(ctx) { mutableStateOf(false) }
    LaunchedEffect(ctx) {
        canBiometric = withContext(Dispatchers.IO) { AppLockManager.canUseSystemBiometric(ctx) }
    }

    var showSetupPinDialog by remember { mutableStateOf(false) }
    var showDisableAuthDialog by remember { mutableStateOf(false) }

    SettingsSectionCard(
        icon = AppIcons.Lock,
        title = "قفل التطبيق والخصوصية",
        subtitle = "حماية البث، فتح الباب، واللقطات بالبصمة أو رمز PIN"
    ) {
        SettingSwitchRow(
            title = "قفل التطبيق بالبصمة / PIN",
            subtitle = if (lockState.enabled) "مفعّل — يطلب التحقق عند فتح التطبيق" else "غير مفعّل — اضغط لتعيين رمز PIN",
            checked = lockState.enabled,
            onCheckedChange = { wantEnable ->
                if (wantEnable) {
                    if (lockState.hasPin) {
                        AppLockManager.updateSettings(ctx) { it.copy(enabled = true) }
                        onToast("تم تفعيل قفل التطبيق")
                    } else {
                        showSetupPinDialog = true
                    }
                } else {
                    showDisableAuthDialog = true
                }
            }
        )

        if (lockState.enabled) {
            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
            if (canBiometric) {
                SettingSwitchRow(
                    title = "الفتح بالبصمة أو قفل الهاتف",
                    subtitle = "دخول سريع وآمن عبر مستشعر الجهاز",
                    checked = lockState.biometricEnabled,
                    onCheckedChange = { v -> AppLockManager.updateSettings(ctx) { it.copy(biometricEnabled = v) } }
                )
                HorizontalDivider(color = p.border.copy(alpha = 0.5f))
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("مهلة إعادة القفل عند الخروج", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = p.textMain)
                val timeouts = remember { listOf("فوري" to 0, "دقيقة" to 60, "5 دقائق" to 300) }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    timeouts.forEach { (lbl, secs) ->
                        val sel = lockState.timeoutSeconds == secs
                        Surface(
                            onClick = { AppLockManager.updateSettings(ctx) { it.copy(timeoutSeconds = secs) } },
                            shape = RoundedCornerShape(10.dp),
                            color = if (sel) p.activePill else p.surface2,
                            border = BorderStroke(1.dp, if (sel) Color.Transparent else p.border),
                            modifier = Modifier.weight(1f).height(34.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(lbl, fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = if (sel) p.activePillText else p.textMuted)
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
            SettingSwitchRow(
                title = "طلب التحقق قبل كشف الأسرار والتصدير",
                subtitle = "يحمي مفاتيح الكاميرا ورمز الربط من العبث",
                checked = lockState.requireAuthForSecrets,
                onCheckedChange = { v -> AppLockManager.updateSettings(ctx) { it.copy(requireAuthForSecrets = v) } }
            )
            HorizontalDivider(color = p.border.copy(alpha = 0.5f))
            SettingSwitchRow(
                title = "طلب التحقق قبل فتح الباب",
                subtitle = "حماية إضافية بالبصمة أو PIN عند فتح الباب",
                checked = lockState.requireAuthForDoorOpen,
                onCheckedChange = { v -> AppLockManager.updateSettings(ctx) { it.copy(requireAuthForDoorOpen = v) } }
            )

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { showSetupPinDialog = true },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, p.borderStrong),
                    modifier = Modifier.weight(1f).height(38.dp)
                ) {
                    Text("تغيير رمز PIN", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.textMain)
                }
                OutlinedButton(
                    onClick = { AppLockManager.lockNow() },
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, p.accentEmerald.copy(alpha = 0.5f)),
                    modifier = Modifier.weight(1f).height(38.dp)
                ) {
                    Text("قفل الآن", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = p.accentEmerald)
                }
            }
        }

        HorizontalDivider(color = p.border.copy(alpha = 0.5f))
        SettingSwitchRow(
            title = "منع تصوير الشاشة وإخفاء المعاينة",
            subtitle = "يحجب شاشة التطبيق في قائمة التطبيقات الأخيرة وتسجيل الشاشة",
            checked = lockState.privacyScreenSecure,
            onCheckedChange = { v ->
                AppLockManager.updateSettings(ctx) { it.copy(privacyScreenSecure = v) }
                onToast(if (v) "تم تفعيل حماية الشاشة من التصوير" else "تم إيقاف حجب تصوير الشاشة")
            }
        )
    }

    if (showSetupPinDialog) {
        var newPin by remember { mutableStateOf("") }
        var confirmPin by remember { mutableStateOf("") }
        var pinErr by remember { mutableStateOf<String?>(null) }
        var savingPin by remember { mutableStateOf(false) }

        SmartActionDialog(
            title = if (lockState.hasPin) "تغيير رمز PIN" else "تعيين رمز PIN للتطبيق",
            icon = AppIcons.Lock,
            iconTint = p.accentEmerald,
            confirmColor = p.accentEmerald,
            confirmContentColor = Color.White,
            confirmEnabled = newPin.length in 4..8 && confirmPin.length in 4..8,
            confirmBusy = savingPin,
            confirmLabel = if (savingPin) "جاري الحفظ..." else "حفظ الرمز",
            bodyText = "اختر رمز PIN من 4 إلى 8 أرقام لحماية التطبيق.",
            onDismiss = { if (!savingPin) showSetupPinDialog = false },
            onConfirm = {
                if (savingPin) return@SmartActionDialog
                if (newPin != confirmPin) {
                    pinErr = "الرمزان غير متطابقين"
                    return@SmartActionDialog
                }
                savingPin = true
                pinErr = null
                scope.launch {
                    val ok = withContext(Dispatchers.Default) { AppLockManager.setPinAndEnable(ctx, newPin) }
                    savingPin = false
                    if (ok) {
                        showSetupPinDialog = false
                        onToast("تم تفعيل قفل التطبيق برمز PIN بنجاح")
                    } else {
                        pinErr = "أدخل 4 إلى 8 أرقام صحيحة"
                    }
                }
            }
        ) {
            OutlinedTextField(
                value = newPin,
                onValueChange = { if (it.length <= 8 && it.all(Char::isDigit)) { newPin = it; pinErr = null } },
                label = { Text("رمز PIN الجديد (4–8 أرقام)") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = confirmPin,
                onValueChange = { if (it.length <= 8 && it.all(Char::isDigit)) { confirmPin = it; pinErr = null } },
                label = { Text("تأكيد رمز PIN") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
            if (!pinErr.isNullOrBlank()) {
                Text(pinErr!!, fontSize = 11.5.sp, color = p.dangerRed, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    if (showDisableAuthDialog) {
        ReAuthGateDialog(
            title = "إيقاف قفل التطبيق",
            subtitle = "أكّد هويتك لإيقاف قفل الحماية",
            onVerified = {
                showDisableAuthDialog = false
                AppLockManager.disableAppLock(ctx)
                onToast("تم إيقاف قفل التطبيق")
            },
            onDismiss = { showDisableAuthDialog = false }
        )
    }
}
