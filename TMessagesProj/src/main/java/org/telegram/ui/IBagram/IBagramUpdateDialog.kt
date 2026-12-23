package org.telegram.ui.IBagram

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.BetaUpdate
import org.telegram.messenger.Emoji
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.BottomSheet
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Stories.recorder.ButtonWithCounterView

/**
 * Native Telegram-styled bottom sheet presenting an available iBagram GitHub Release update
 * with version/size/ABI summary, formatted changelog, and Download / Install / Remind Later buttons.
 */
class IBagramUpdateDialog(
    context: Context,
    private val appUpdate: BetaUpdate,
) : BottomSheet(context, false) {

    private val scrollView: NestedScrollView
    private val linearLayout: LinearLayout
    private val shadow: View
    private var shadowAnimation: AnimatorSet? = null
    private var scrollOffsetY = 0
    private val location = IntArray(2)

    init {
        setCanceledOnTouchOutside(true)
        setApplyTopPadding(false)
        setApplyBottomPadding(false)

        val sheetBg = ContextCompat.getDrawable(context, R.drawable.sheet_shadow_round)?.mutate()?.apply {
            colorFilter = PorterDuffColorFilter(Theme.getColor(Theme.key_dialogBackground), PorterDuff.Mode.MULTIPLY)
        }
        shadowDrawable = sheetBg

        val container = object : FrameLayout(context) {
            override fun setTranslationY(translationY: Float) {
                super.setTranslationY(translationY)
                updateScrollOffset()
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (ev.action == MotionEvent.ACTION_DOWN && scrollOffsetY != 0 && ev.y < scrollOffsetY) {
                    dismiss()
                    return true
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(e: MotionEvent): Boolean =
                !isDismissed && super.onTouchEvent(e)

            override fun onDraw(canvas: Canvas) {
                val top = (scrollOffsetY - backgroundPaddingTop - translationY).toInt()
                shadowDrawable?.setBounds(0, top, measuredWidth, measuredHeight)
                shadowDrawable?.draw(canvas)
            }
        }.apply {
            setWillNotDraw(false)
        }
        containerView = container

        scrollView = object : NestedScrollView(context) {
            private var ignoreLayout = false

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = MeasureSpec.getSize(heightMeasureSpec)
                measureChildWithMargins(linearLayout, widthMeasureSpec, 0, heightMeasureSpec, 0)
                val contentHeight = linearLayout.measuredHeight
                var padding = height / 5 * 2
                val visiblePart = height - padding
                if (contentHeight - visiblePart < dp(90f) || contentHeight < height / 2 + dp(90f)) {
                    padding = height - contentHeight
                }
                if (padding < 0) padding = 0
                if (paddingTop != padding) {
                    ignoreLayout = true
                    setPadding(0, padding, 0, 0)
                    ignoreLayout = false
                }
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                updateScrollOffset()
            }

            override fun requestLayout() {
                if (ignoreLayout) return
                super.requestLayout()
            }

            override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
                super.onScrollChanged(l, t, oldl, oldt)
                updateScrollOffset()
            }
        }.apply {
            isFillViewport = true
            setWillNotDraw(false)
            clipToPadding = false
            isVerticalScrollBarEnabled = false
        }
        container.addView(scrollView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT.toFloat(), Gravity.LEFT or Gravity.TOP, 0f, 0f, 0f, 130f))

        linearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(linearLayout, LayoutHelper.createScroll(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT or Gravity.TOP))

        val titleView = TextView(context).apply {
            typeface = AndroidUtilities.bold()
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
            setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            text = LocaleController.getString(R.string.IBagramUpdateTitle)
        }
        linearLayout.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 23, 18, 23, 0))

        val updater = IBagramUpdaterController.getInstance()
        val sizeBytes = updater.updateFileSize
        val abi = updater.updateAbi
        val metaText = buildString {
            if (sizeBytes > 0L) {
                append(LocaleController.formatString(R.string.AppUpdateVersionAndSize, appUpdate.version, AndroidUtilities.formatFileSize(sizeBytes)))
            } else {
                append("v").append(appUpdate.version)
            }
            if (!abi.isNullOrEmpty()) {
                append(" (").append(abi).append(")")
            }
        }

        val subtitleView = TextView(getContext()).apply {
            setTextColor(Theme.getColor(Theme.key_dialogTextGray3))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
            text = metaText
        }
        linearLayout.addView(subtitleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 23, 4, 23, 6))

        val changelogRaw = appUpdate.changelog?.takeIf { it.isNotBlank() }
            ?: LocaleController.getString(R.string.AppUpdateChangelogEmpty)
        val changelogTextView = TextView(getContext()).apply {
            setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            movementMethod = AndroidUtilities.LinkMovementMethodMy()
            setLinkTextColor(Theme.getColor(Theme.key_dialogTextLink))
            gravity = Gravity.LEFT or Gravity.TOP
            setLineSpacing(dp(2f).toFloat(), 1f)
            val tagged = AndroidUtilities.replaceTags(changelogRaw)
            text = Emoji.replaceEmoji(tagged, paint.fontMetricsInt, false)
            NotificationCenter.listenEmojiLoading(this)
        }
        linearLayout.addView(changelogTextView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT or Gravity.TOP, 23, 12, 23, 16))

        shadow = View(context).apply {
            setBackgroundColor(Theme.getColor(Theme.key_dialogShadowLine))
            alpha = 0f
            tag = 1
        }
        val shadowLp = FrameLayout.LayoutParams(LayoutHelper.MATCH_PARENT, AndroidUtilities.getShadowHeight(), Gravity.BOTTOM or Gravity.LEFT).apply {
            bottomMargin = dp(130f)
        }
        container.addView(shadow, shadowLp)

        val doneButton = ButtonWithCounterView(context, null)
        val downloadedFile = ApplicationLoader.applicationLoaderInstance.getDownloadedUpdateFile()
        if (downloadedFile != null && downloadedFile.exists()) {
            doneButton.setText(LocaleController.getString(R.string.AppUpdateNow), false)
            doneButton.setOnClickListener {
                val activity = AndroidUtilities.findActivity(getContext()) ?: return@setOnClickListener
                IBagramUpdaterController.getInstance().installUpdate(activity, downloadedFile)
                dismiss()
            }
        } else {
            doneButton.setText(LocaleController.getString(R.string.AppUpdateDownloadNow), false)
            doneButton.setOnClickListener {
                ApplicationLoader.applicationLoaderInstance.downloadUpdate()
                dismiss()
            }
        }
        container.addView(doneButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48f, Gravity.FILL_HORIZONTAL or Gravity.BOTTOM, 20f, 0f, 20f, (48 + 4 + 8).toFloat()))

        val laterButton = ButtonWithCounterView(context, false, null).apply {
            setText(LocaleController.getString(R.string.AppUpdateRemindMeLater), false)
            setOnClickListener { dismiss() }
        }
        container.addView(laterButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48f, Gravity.FILL_HORIZONTAL or Gravity.BOTTOM, 20f, 4f, 20f, 8f))
    }

    private fun runShadowAnimation(show: Boolean) {
        if (show && shadow.tag != null || !show && shadow.tag == null) {
            shadow.tag = if (show) null else 1
            if (show) shadow.visibility = View.VISIBLE
            shadowAnimation?.cancel()
            shadowAnimation = AnimatorSet().apply {
                playTogether(ObjectAnimator.ofFloat(shadow, View.ALPHA, if (show) 1f else 0f))
                duration = 150
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (shadowAnimation === animation) {
                            if (!show) shadow.visibility = View.INVISIBLE
                            shadowAnimation = null
                        }
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        if (shadowAnimation === animation) shadowAnimation = null
                    }
                })
                start()
            }
        }
    }

    private fun updateScrollOffset() {
        val child = linearLayout.getChildAt(0) ?: return
        child.getLocationInWindow(location)
        val top = location[1] - dp(24f)
        val newOffset = maxOf(0, top)
        runShadowAnimation(location[1] + linearLayout.measuredHeight > container.measuredHeight - dp(113f))
        if (scrollOffsetY != newOffset) {
            scrollOffsetY = newOffset
            scrollView.invalidate()
        }
    }
}
