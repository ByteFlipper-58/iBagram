package org.telegram.ui.IBagram

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.FragmentActivity
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.LaunchActivity
import org.telegram.ui.Stories.recorder.ButtonWithCounterView

/**
 * Biometric & device credential (PIN / pattern / password) authentication helper
 * protecting iBagram's Global History and Chat History screens when enabled.
 */
object IBagramHistoryLockHelper {

    @JvmStatic
    fun canAuthenticate(context: Context): Boolean {
        return try {
            val bm = BiometricManager.from(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val res = bm.canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                res == BiometricManager.BIOMETRIC_SUCCESS
            } else {
                val bioOk = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) ==
                    BiometricManager.BIOMETRIC_SUCCESS
                val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val pinOk = km != null && km.isDeviceSecure
                bioOk || pinOk
            }
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryLockHelper: canAuthenticate failed", e)
            false
        }
    }

    @JvmStatic
    fun authenticate(
        activity: Activity?,
        title: String,
        subtitle: String,
        onSuccess: () -> Unit,
        onFailure: ((String?) -> Unit)? = null,
    ) {
        val host = (activity as? FragmentActivity) ?: (LaunchActivity.instance as? FragmentActivity)
        if (host == null) {
            onFailure?.invoke(LocaleController.getString(R.string.IBagramHistoryLockUnavailable))
            return
        }
        if (!canAuthenticate(host)) {
            onFailure?.invoke(LocaleController.getString(R.string.IBagramHistoryLockUnavailable))
            return
        }
        try {
            val executor = ContextCompat.getMainExecutor(host)
            val prompt = BiometricPrompt(
                host,
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        val silentCancel = errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                            errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                            errorCode == BiometricPrompt.ERROR_CANCELED
                        onFailure?.invoke(if (silentCancel) null else errString.toString())
                    }

                    override fun onAuthenticationFailed() {
                        // System UI handles retry feedback automatically
                    }
                }
            )
            val builder = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            } else {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }
            prompt.authenticate(builder.build())
        } catch (e: Throwable) {
            FileLog.e("IBagramHistoryLockHelper: authenticate failed", e)
            onFailure?.invoke(e.localizedMessage)
        }
    }

    fun createLockOverlay(
        context: Context,
        resourcesProvider: Theme.ResourcesProvider?,
        onUnlockClick: () -> Unit,
    ): FrameLayout {
        val accent = Theme.getColor(Theme.key_featuredStickers_addButton, resourcesProvider)
        val primary = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourcesProvider)
        val secondary = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourcesProvider)

        return FrameLayout(context).apply {
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, resourcesProvider))
            isClickable = true
            isFocusable = true

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(AndroidUtilities.dp(32f), AndroidUtilities.dp(24f), AndroidUtilities.dp(32f), AndroidUtilities.dp(24f))
            }

            val badge = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ColorUtils.setAlphaComponent(accent, 30))
                }
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.ic_lock_white)
                        colorFilter = PorterDuffColorFilter(accent, PorterDuff.Mode.SRC_IN)
                    },
                    LayoutHelper.createFrame(32, 32, Gravity.CENTER),
                )
            }
            col.addView(badge, LayoutHelper.createLinear(76, 76, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 18))

            col.addView(
                TextView(context).apply {
                    text = LocaleController.getString(R.string.IBagramHistoryLockedTitle)
                    setTextColor(primary)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19f)
                    typeface = AndroidUtilities.bold()
                    gravity = Gravity.CENTER
                },
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT),
            )

            col.addView(
                TextView(context).apply {
                    text = LocaleController.getString(R.string.IBagramHistoryLockedSubtitle)
                    setTextColor(secondary)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                    gravity = Gravity.CENTER
                    setLineSpacing(AndroidUtilities.dp(2f).toFloat(), 1f)
                },
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0f, 8f, 0f, 24f),
            )

            val unlockBtn = ButtonWithCounterView(context, resourcesProvider).apply {
                setRound()
                setText(LocaleController.getString(R.string.IBagramHistoryUnlockButton), false)
                setOnClickListener { onUnlockClick() }
            }
            col.addView(unlockBtn, LayoutHelper.createLinear(220, 48, Gravity.CENTER_HORIZONTAL))

            addView(col, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))
        }
    }
}
