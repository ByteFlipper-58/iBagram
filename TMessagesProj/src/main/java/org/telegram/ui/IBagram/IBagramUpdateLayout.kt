package org.telegram.ui.IBagram

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Activity
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.AnimatedTextView
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.MediaActionDrawable
import org.telegram.ui.Components.RadialProgress2
import org.telegram.ui.IUpdateLayout

/**
 * Native Telegram bottom OTA update bar mounted inside MainTabsActivity's UpdateLayoutWrapper.
 * Mirrors Telegram Beta/Standalone update banner with animated status text, RadialProgress2
 * circular download indicator, and right-aligned APK size.
 */
class IBagramUpdateLayout(
    private val activity: Activity,
    private val sideMenuContainer: ViewGroup?,
) : IUpdateLayout(activity, sideMenuContainer) {

    private var updateLayout: FrameLayout? = null
    private var updateLayoutIcon: RadialProgress2? = null
    private var updateTextView: AnimatedTextView? = null
    private var updateSizeTextView: AnimatedTextView.AnimatedTextDrawable? = null

    override fun updateFileProgress(args: Array<Any>?) {
        val layout = updateLayout ?: return
        val textView = updateTextView ?: return
        val icon = updateLayoutIcon ?: return
        if (ApplicationLoader.applicationLoaderInstance.isDownloadingUpdate()) {
            val progress = ApplicationLoader.applicationLoaderInstance.getDownloadingUpdateProgress()
            icon.setProgress(progress, true)
            textView.setText(LocaleController.formatString(R.string.AppUpdateDownloading, (progress * 100f).toInt()))
            layout.invalidate()
        }
    }

    override fun createUpdateUI(currentAccount: Int) {
        val container = sideMenuContainer ?: return
        if (updateLayout != null) return

        val bar = FrameLayout(activity).apply {
            visibility = View.INVISIBLE
            translationY = dp(44f).toFloat()
            background = Theme.getSelectorDrawable(0x40ffffff, false)
            setOnClickListener {
                val icon = updateLayoutIcon ?: return@setOnClickListener
                when (icon.icon) {
                    MediaActionDrawable.ICON_DOWNLOAD -> {
                        ApplicationLoader.applicationLoaderInstance.downloadUpdate()
                        updateAppUpdateViews(currentAccount, true)
                    }
                    MediaActionDrawable.ICON_CANCEL -> {
                        ApplicationLoader.applicationLoaderInstance.cancelDownloadingUpdate()
                        updateAppUpdateViews(currentAccount, true)
                    }
                    else -> {
                        val file = ApplicationLoader.applicationLoaderInstance.getDownloadedUpdateFile()
                        IBagramUpdaterController.getInstance().installUpdate(activity, file)
                    }
                }
            }
        }
        container.addView(bar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 44, Gravity.LEFT or Gravity.BOTTOM))
        updateLayout = bar

        val sizeDrawable = AnimatedTextView.AnimatedTextDrawable(true, true, true).apply {
            setTextSize(dp(14f).toFloat())
            setTypeface(AndroidUtilities.bold())
            setGravity(Gravity.RIGHT or Gravity.CENTER_VERTICAL)
            setTextColor(0xccffffff.toInt())
        }
        updateSizeTextView = sizeDrawable

        val textView = object : AnimatedTextView(activity, true, true, true) {
            override fun onDraw(canvas: Canvas) {
                sizeDrawable.setBounds(0, 0, measuredWidth - dp(20f), measuredHeight)
                sizeDrawable.draw(canvas)

                canvas.save()
                canvas.translate(dp(15f).toFloat(), 0f)
                super.onDraw(canvas)
                canvas.translate((measuredWidth - width()) / 2f - dp(30f), dp(11f).toFloat())
                updateLayoutIcon?.draw(canvas)
                canvas.restore()
            }

            override fun verifyDrawable(who: Drawable): Boolean =
                super.verifyDrawable(who) || who === sizeDrawable
        }.apply {
            setTextSize(dp(15f).toFloat())
            setTypeface(AndroidUtilities.bold())
            setTextColor(0xffffffff.toInt())
            setGravity(Gravity.CENTER)
            setText(LocaleController.getString(R.string.IBagramUpdateTitle), false)
        }
        sizeDrawable.callback = textView
        bar.addView(textView, LayoutHelper.createFrameMatchParent())
        updateTextView = textView

        val accentColor = Theme.getColor(Theme.key_featuredStickers_addButton)
        updateLayoutIcon = RadialProgress2(textView).apply {
            setColors(0xffffffff.toInt(), 0xffffffff.toInt(), accentColor, accentColor)
            setProgressRect(0, 0, dp(22f), dp(22f))
            setCircleRadius(dp(11f))
            setAsMini()
        }
    }

    override fun updateAppUpdateViews(currentAccount: Int, animated: Boolean) {
        val container = sideMenuContainer ?: return
        val app = ApplicationLoader.applicationLoaderInstance
        if (app.getUpdate() != null) {
            createUpdateUI(currentAccount)
            val bar = updateLayout ?: return
            val icon = updateLayoutIcon ?: return
            val textView = updateTextView ?: return

            val file = app.getDownloadedUpdateFile()
            val showSize: Boolean
            when {
                file != null && file.exists() -> {
                    icon.setIcon(MediaActionDrawable.ICON_UPDATE, true, animated)
                    textView.setText(LocaleController.getString(R.string.AppUpdateNow), animated)
                    showSize = false
                }
                app.isDownloadingUpdate() -> {
                    icon.setIcon(MediaActionDrawable.ICON_CANCEL, true, animated)
                    val progress = app.getDownloadingUpdateProgress()
                    icon.setProgress(progress, animated)
                    textView.setText(LocaleController.formatString(R.string.AppUpdateDownloading, (progress * 100f).toInt()), animated)
                    showSize = false
                }
                else -> {
                    icon.setIcon(MediaActionDrawable.ICON_DOWNLOAD, true, animated)
                    textView.setText(LocaleController.getString(R.string.IBagramUpdateTitle), animated)
                    showSize = true
                }
            }

            val sizeBytes = IBagramUpdaterController.getInstance().updateFileSize
            val sizeText = if (showSize && sizeBytes > 0L) AndroidUtilities.formatFileSize(sizeBytes) else null
            updateSizeTextView?.setText(sizeText, animated)

            if (bar.tag != null) {
                return
            }
            bar.visibility = View.VISIBLE
            bar.tag = 1
            container.requestLayout()
            if (animated) {
                bar.animate()
                    .translationY(0f)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT)
                    .setListener(null)
                    .setDuration(180)
                    .start()
            } else {
                bar.translationY = 0f
            }
        } else {
            val bar = updateLayout ?: return
            if (bar.tag == null) return
            bar.tag = null
            if (animated) {
                bar.animate()
                    .translationY(dp(44f).toFloat())
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT)
                    .setListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (bar.tag == null) {
                                bar.visibility = View.INVISIBLE
                                container.requestLayout()
                            }
                        }
                    })
                    .setDuration(180)
                    .start()
            } else {
                bar.translationY = dp(44f).toFloat()
                bar.visibility = View.INVISIBLE
                container.requestLayout()
            }
        }
    }
}
