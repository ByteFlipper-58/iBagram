package org.telegram.ui.Clips

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.TextureView
import android.view.ViewGroup
import android.widget.ImageView
import androidx.media3.common.C
import androidx.media3.common.Player
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileStreamLoadOperation
import org.telegram.ui.Components.CubicBezierInterpolator
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.VideoPlayer
import org.telegram.ui.LaunchActivity
import org.telegram.ui.MainTabsActivity
import org.telegram.utils.pip.PipContent
import org.telegram.utils.pip.PipCoordinator
import org.telegram.utils.pip.PipSession
import org.telegram.utils.pip.PipTextureView

class ClipsPipController private constructor() : PipContent {

    private var currentAccount = 0
    private var feedController: ClipsFeedController? = null
    var activeTab = 0
        private set
    var activeIndex = 0
        private set
    var currentClip: ClipItem? = null
        private set
    private var videoPlayer: VideoPlayer? = null
    private var pipSession: PipSession? = null
    private var pipTextureView: PipTextureView? = null
    private val lastFloatingRect = RectF()
    private var hasLastFloatingRect = false
    private var completed = false

    val isActive: Boolean
        get() = pipSession?.isAlive == true && videoPlayer != null

    fun getLastFloatingRect(out: RectF): Boolean {
        val session = pipSession
        if (session != null && session.getFloatingRect(out) && !out.isEmpty) {
            lastFloatingRect.set(out)
            hasLastFloatingRect = true
            return true
        }
        if (hasLastFloatingRect && !lastFloatingRect.isEmpty) {
            out.set(lastFloatingRect)
            return true
        }
        return false
    }

    fun startPip(
        activity: Activity,
        currentAccount: Int,
        feedController: ClipsFeedController,
        tab: Int,
        index: Int,
        player: VideoPlayer,
        placeholder: Bitmap?,
    ): Boolean {
        val items = feedController.getItems(tab)
        if (index !in items.indices) return false
        pipSession?.takeIf { it.isAlive }?.dismiss()

        this.currentAccount = currentAccount
        this.feedController = feedController
        this.activeTab = tab
        this.activeIndex = index
        this.currentClip = items[index]
        this.videoPlayer = player
        this.completed = false
        this.hasLastFloatingRect = false

        val session = PipCoordinator.getInstance().register(this)
        pipSession = session
        val textureView = session.startFloating(activity, placeholder, true)
        if (textureView == null) {
            session.release()
            pipSession = null
            videoPlayer = null
            return false
        }
        pipTextureView = textureView
        player.setLooping(false)
        player.setDelegate(pipPlayerDelegate)
        player.setTextureView(textureView)
        if (!player.isPlaying) player.play()
        session.invalidate()
        return true
    }

    fun absorbIntoClips(targetTextureView: TextureView): VideoPlayer? {
        val session = pipSession ?: return null
        if (!isActive) return null
        if (session.getFloatingRect(lastFloatingRect) && !lastFloatingRect.isEmpty) {
            hasLastFloatingRect = true
        }
        val player = videoPlayer
        videoPlayer = null
        pipSession = null
        pipTextureView = null

        player?.apply {
            setTextureView(null)
            setTextureView(targetTextureView)
            setLooping(true)
        }
        session.completeExpand { surfaceTexture -> surfaceTexture?.release() }
        return player
    }

    fun dismiss() {
        pipSession?.dismiss()
    }

    private fun switchClip(delta: Int) {
        val feed = feedController ?: return
        val player = videoPlayer ?: return
        if (!isActive) return

        val items = feed.getItems(activeTab)
        val next = activeIndex + delta
        if (next !in items.indices) return

        activeIndex = next
        val nextClip = items[next]
        currentClip = nextClip
        completed = false
        feed.maybeLoadMore(activeTab, activeIndex)

        val tv = pipTextureView
        val parent = tv?.parent as? ViewGroup
        if (tv != null && parent != null) {
            val h = maxOf(tv.height, parent.height)
            val oldFrame = try {
                if (tv.isAvailable && tv.width > 0 && tv.height > 0) tv.bitmap else null
            } catch (_: Throwable) {
                null
            }
            if (oldFrame != null && h > 0) {
                val outgoing = ImageView(parent.context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(oldFrame)
                }
                val idx = parent.indexOfChild(tv)
                parent.addView(
                    outgoing,
                    minOf(parent.childCount, idx + 1),
                    LayoutHelper.createFrameMatchParent(),
                )
                outgoing.animate()
                    .translationY(if (delta > 0) -h.toFloat() else h.toFloat())
                    .alpha(0.4f)
                    .setDuration(240)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .withEndAction {
                        parent.removeView(outgoing)
                        outgoing.setImageBitmap(null)
                        if (!oldFrame.isRecycled) oldFrame.recycle()
                    }
                    .start()
            }
            val incomingStart = if (h > 0) (if (delta > 0) h.toFloat() else -h.toFloat()) else (if (delta > 0) 120f else -120f)
            tv.animate().cancel()
            tv.translationY = incomingStart
            tv.alpha = 0.85f
            tv.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(240)
                .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                .start()
        }
        prepareClipOnPlayer(currentAccount, player, nextClip)
        pipSession?.invalidate()
    }

    private val pipPlayerDelegate = object : VideoPlayer.VideoPlayerDelegate {
        override fun onStateChanged(playWhenReady: Boolean, playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                completed = true
                val feed = feedController
                if (feed != null && activeIndex + 1 < feed.getItems(activeTab).size) {
                    switchClip(1)
                } else {
                    pipSession?.onVideoCompleted()
                }
            } else {
                if (playbackState == Player.STATE_READY) completed = false
                pipSession?.invalidate()
            }
        }

        override fun onError(player: VideoPlayer, e: Exception) {
            pipSession?.invalidate()
        }

        override fun onVideoSizeChanged(width: Int, height: Int, unappliedRotationDegrees: Int, pixelWidthHeightRatio: Float) {
            pipSession?.invalidate()
        }

        override fun onRenderedFirstFrame() {}
    }

    override fun getContentWidth(): Int = 9
    override fun getContentHeight(): Int = 16
    override fun getFloatingCornerRadiusDp(): Float = 16f
    override fun hasClipSwitchControls(): Boolean = false
    override fun supportsVerticalClipSwipe(): Boolean = true
    override fun onSwitchNextClip() = switchClip(1)
    override fun onSwitchPrevClip() = switchClip(-1)
    override fun expandOnDoubleTap(): Boolean = true
    override fun isPlaying(): Boolean = videoPlayer?.isPlaying == true
    override fun isCompleted(): Boolean = completed
    override fun play() { videoPlayer?.play() }
    override fun pause() { videoPlayer?.pause() }
    override fun getDuration(): Long = videoPlayer?.duration ?: C.TIME_UNSET
    override fun getCurrentPosition(): Long = videoPlayer?.currentPosition ?: 0L
    override fun getBufferedProgress(): Float = (videoPlayer?.bufferedPercentage ?: 0) / 100f
    override fun seekTo(positionMs: Long) { videoPlayer?.seekTo(positionMs) }
    override fun getMediaSessionPlayer(): Player? = videoPlayer?.player
    override fun needsPipOutsideApp(): Boolean = isPlaying()
    override fun isPrimaryVisible(): Boolean = false
    override fun getPrimaryVideoRect(outScreenRect: Rect) = outScreenRect.setEmpty()

    override fun releasePrimary(target: PipTextureView) {
        videoPlayer?.apply {
            setTextureView(null)
            setTextureView(target)
        }
    }

    override fun restorePrimary(surfaceTexture: SurfaceTexture) = surfaceTexture.release()

    override fun onExpandRequested() {
        val layout = LaunchActivity.instance?.actionBarLayout ?: return
        while (layout.fragmentStack.size > 1 && layout.lastFragment !is MainTabsActivity) {
            layout.closeLastFragment(false)
        }
        (layout.lastFragment as? MainTabsActivity)?.openClipsTab(activeTab, activeIndex)
    }

    override fun onDismissed() {
        videoPlayer?.apply {
            setTextureView(null)
            releasePlayer(true)
        }
        videoPlayer = null
        pipTextureView = null
        pipSession = null
        currentClip = null
        hasLastFloatingRect = false
    }

    companion object {
        @Volatile
        private var instance: ClipsPipController? = null

        @JvmStatic
        fun getInstance(): ClipsPipController =
            instance ?: synchronized(this) { instance ?: ClipsPipController().also { instance = it } }

        fun prepareClipOnPlayer(currentAccount: Int, player: VideoPlayer, clip: ClipItem) {
            val doc = clip.document
            val loader = FileLoader.getInstance(currentAccount)
            var file = loader.getPathToAttach(doc, false)
            if (file == null || !file.exists()) {
                file = loader.getPathToAttach(doc, true)
            }
            when {
                file != null && file.exists() -> player.preparePlayer(Uri.fromFile(file), "other")
                clip.messageObject.hasVideoQualities() || clip.messageObject.canStreamVideo() -> {
                    val ref = loader.getFileReference(clip.messageObject)
                    val qualities = VideoPlayer.getQualities(currentAccount, doc, null, ref, false)
                    if (!qualities.isNullOrEmpty()) {
                        player.preparePlayer(qualities, VideoPlayer.getSavedQuality(qualities, clip.messageObject))
                    } else {
                        player.preparePlayer(FileStreamLoadOperation.prepareUri(currentAccount, doc, clip.messageObject), "other")
                    }
                }
                else -> player.preparePlayer(FileStreamLoadOperation.prepareUri(currentAccount, doc, clip.messageObject), "other")
            }
            player.play()
        }
    }
}
