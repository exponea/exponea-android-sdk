package com.exponea.sdk.view

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.res.Resources
import android.util.AttributeSet
import android.widget.RelativeLayout
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.exponea.sdk.Exponea
import com.exponea.sdk.R
import com.exponea.sdk.models.ContentBlockCarouselCallback
import com.exponea.sdk.models.ContentBlockSelector
import com.exponea.sdk.services.OnIntegrationStoppedCallback
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAccessibilityDelegate
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselAdapter
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselViewController
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselViewController.Companion.DEFAULT_MAX_MESSAGES_COUNT
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselViewController.Companion.DEFAULT_SCROLL_DELAY
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselViewController.Companion.EMPTY_PLACEHOLDER_ID
import com.exponea.sdk.services.inappcontentblock.ContentBlockCarouselViewHolder
import com.exponea.sdk.services.inappcontentblock.CustomTabsCarouselViewCallback
import com.exponea.sdk.services.inappcontentblock.CustomTabsCarouselViewHelper
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.UrlOpener
import com.exponea.sdk.util.ensureOnMainThread

class ContentBlockCarouselView : RelativeLayout, OnIntegrationStoppedCallback {

    var behaviourCallback: ContentBlockCarouselCallback?
        get() = viewController.behaviourCallback
        set(value) {
            viewController.behaviourCallback = value
        }

    var contentBlockSelector: ContentBlockSelector
        get() = viewController.contentBlockSelector
        set(value) {
            viewController.contentBlockSelector = value
        }

    private lateinit var viewPager: ViewPager2
    internal lateinit var viewController: ContentBlockCarouselViewController

    internal lateinit var customTabsHelper: CustomTabsCarouselViewHelper

    // Xml UI constructors
    constructor(context: Context) : this(context, null)
    constructor(context: Context, attrs: AttributeSet?) : this(context, attrs, 0)
    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(context, attrs, defStyleAttr) {
        init(
            context,
            readPlaceholderId(context, attrs, defStyleAttr, 0),
            readMaxMessagesCount(context, attrs, defStyleAttr, 0),
            readScrollDelay(context, attrs, defStyleAttr, 0)
        )
    }
    constructor(context: Context, attrs: AttributeSet?, sAttrs: Int, sRes: Int) : super(context, attrs, sAttrs, sRes) {
        init(
            context,
            readPlaceholderId(context, attrs, sAttrs, sRes),
            readMaxMessagesCount(context, attrs, sAttrs, sRes),
            readScrollDelay(context, attrs, sAttrs, sRes)
        )
    }
    // Dynamic UI constructors
    constructor(
        context: Context,
        placeholderId: String,
        maxMessagesCount: Int = DEFAULT_MAX_MESSAGES_COUNT,
        scrollDelay: Int = DEFAULT_SCROLL_DELAY
    ) : this(context, placeholderId, maxMessagesCount, scrollDelay, null, 0)
    constructor(
        context: Context,
        placeholderId: String,
        maxMessagesCount: Int = DEFAULT_MAX_MESSAGES_COUNT,
        scrollDelay: Int = DEFAULT_SCROLL_DELAY,
        attrs: AttributeSet?
    ) : this(context, placeholderId, maxMessagesCount, scrollDelay, attrs, 0)
    constructor(
        context: Context,
        placeholderId: String,
        maxMessagesCount: Int = DEFAULT_MAX_MESSAGES_COUNT,
        scrollDelay: Int = DEFAULT_SCROLL_DELAY,
        attrs: AttributeSet?,
        sAttrs: Int
    ) : super(context, attrs, sAttrs) {
        init(context, placeholderId, maxMessagesCount, scrollDelay)
    }
    constructor(
        context: Context,
        placeholderId: String,
        maxMessagesCount: Int = DEFAULT_MAX_MESSAGES_COUNT,
        scrollDelay: Int = DEFAULT_SCROLL_DELAY,
        attrs: AttributeSet?,
        sAttrs: Int,
        sRes: Int
    ) : super(context, attrs, sAttrs, sRes) {
        init(context, placeholderId, maxMessagesCount, scrollDelay)
    }
    private fun readPlaceholderId(context: Context, attrs: AttributeSet?, defStyleAttr: Int, sRes: Int): String {
        val typedArray = context.obtainStyledAttributes(attrs, R.styleable.ContentBlockCarouselView, defStyleAttr, sRes)
        val placeholderId = typedArray.getString(R.styleable.ContentBlockCarouselView_placeholderId)
        typedArray.recycle()
        return placeholderId ?: EMPTY_PLACEHOLDER_ID
    }
    private fun readMaxMessagesCount(context: Context, attrs: AttributeSet?, defStyleAttr: Int, sRes: Int): Int {
        val typedArray = context.obtainStyledAttributes(attrs, R.styleable.ContentBlockCarouselView, defStyleAttr, sRes)
        val maxMessagesCount = typedArray.getInt(
            R.styleable.ContentBlockCarouselView_maxMessagesCount,
            DEFAULT_MAX_MESSAGES_COUNT
        )
        typedArray.recycle()
        return maxMessagesCount
    }
    private fun readScrollDelay(context: Context, attrs: AttributeSet?, defStyleAttr: Int, sRes: Int): Int {
        val typedArray = context.obtainStyledAttributes(attrs, R.styleable.ContentBlockCarouselView, defStyleAttr, sRes)
        val scrollDelay = typedArray.getInt(R.styleable.ContentBlockCarouselView_scrollDelay, DEFAULT_SCROLL_DELAY)
        typedArray.recycle()
        return scrollDelay
    }

    // Lint accepts only OFFSCREEN_PAGE_LIMIT_DEFAULT for offscreenPageLimit, but any value >= 1 is valid
    @SuppressLint("WrongConstant")
    private fun init(
        context: Context,
        placeholderId: String,
        maxMessagesCount: Int,
        scrollDelay: Int
    ) {
        Logger.i(this, "InAppCbCarousel: Initializing Carousel for content block placeholder ID: $placeholderId")
        if (placeholderId == EMPTY_PLACEHOLDER_ID) {
            Logger.e(this, "InAppCbCarousel: Placeholder ID is required")
        }
        this.viewController = ContentBlockCarouselViewController(
            this,
            placeholderId,
            maxMessagesCount,
            scrollDelay
        )
        this.customTabsHelper = CustomTabsCarouselViewHelper(
            context,
            CustomTabsCarouselViewCallback(viewController)
        )
        inflate(context, R.layout.inapp_content_block_carousel, this)
        this.viewPager = findViewById(R.id.content_block_carousel_pager)
        this.viewPager.adapter = viewController.contentBlockCarouselAdapter
        // Neighbour pages are rendered in advance, so carousel scrolls to already shown content
        this.viewPager.offscreenPageLimit = ContentBlockCarouselAdapter.PRELOADED_PAGES
        // Pages are rebound and moved inside of adapter without animations, see `ContentBlockCarouselAdapter`
        (this.viewPager.getChildAt(0) as? RecyclerView)?.itemAnimator = null
        // Carousel is the pager for accessibility services, see `ContentBlockCarouselAccessibilityDelegate`
        ViewCompat.setImportantForAccessibility(this.viewPager, ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_NO)
        if (ViewCompat.getImportantForAccessibility(this) == ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_AUTO) {
            ViewCompat.setImportantForAccessibility(this, ViewCompat.IMPORTANT_FOR_ACCESSIBILITY_YES)
        }
        ViewCompat.setAccessibilityDelegate(this, ContentBlockCarouselAccessibilityDelegate(viewController))
        this.viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrollStateChanged(state: Int) {
                super.onPageScrollStateChanged(state)
                viewController.onPageScrollStateChanged(
                    state,
                    viewPager.currentItem
                )
            }
        })
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Logger.v(this, "InAppCbCarousel: View is attached to window")
        Exponea.deintegration.registerForIntegrationStopped(this)
        Exponea.deintegration.registerForIntegrationStopped(viewController)
        viewController.onViewAttachedToWindow()
        customTabsHelper.bindCustomTabsService()
    }

    override fun onDetachedFromWindow() {
        Logger.v(this, "InAppCbCarousel: View is detached from window")
        viewController.onViewDetachedFromWindow()
        Exponea.deintegration.unregisterForIntegrationStopped(this)
        Exponea.deintegration.unregisterForIntegrationStopped(viewController)
        customTabsHelper.unbindCustomTabsService()
        super.onDetachedFromWindow()
    }

    fun reload() {
        Logger.i(this, "InAppCbCarousel: Reload requested programmatically")
        viewController.reload()
    }

    fun getShownContentBlock() = viewController.getShownContentBlock()

    fun getShownIndex() = viewController.getShownIndex()

    fun getShownCount() = viewController.getShownCount()

    internal fun setCurrentItem(item: Int, smoothScroll: Boolean) {
        viewPager.setCurrentItem(item, smoothScroll)
        if (!smoothScroll) {
            // ViewPager2 ignores request for its current item, but after change of pages in adapter
            // another page may be on this position and it has to be shown
            (viewPager.getChildAt(0) as? RecyclerView)?.scrollToPosition(viewPager.currentItem)
        }
    }

    internal fun getCurrentItem(): Int = viewPager.currentItem

    internal fun isScrollIdle(): Boolean = viewPager.scrollState == ViewPager2.SCROLL_STATE_IDLE

    /**
     * Returns true if pages have been changed (or not shown at all) and layout has not reflected it yet.
     */
    internal fun hasPendingPageChanges(): Boolean {
        return (viewPager.getChildAt(0) as? RecyclerView)?.hasPendingAdapterUpdates() == true
    }

    internal fun recalculateHeightIfNeeded(onlyCurrentView: Boolean) {
        if (onlyCurrentView) {
            Logger.v(this, "InAppCbCarousel: Recalculating height for current view")
        } else {
            Logger.v(this, "InAppCbCarousel: Recalculating height for current view and views around it")
        }
        if (layoutParams == null || layoutParams.height != LayoutParams.WRAP_CONTENT) {
            Logger.v(this, "InAppCbCarousel: Auto-height is not set, skipping")
            return
        }
        val viewHolderScope = collectActivePlaceholderViews(onlyCurrentView)
        val planned = post {
            val highestValue = viewHolderScope.mapNotNull {
                if (!it.isReadyForHeightMeasurement) {
                    Logger.v(this, "InAppCbCarousel: Content block is still rendering, skipping height measurement")
                    return@mapNotNull null
                }
                if (!it.isLaidOut || it.width == 0) {
                    Logger.v(this, "InAppCbCarousel: View not yet laid out, skipping height measurement")
                    return@mapNotNull null
                }
                it.measure(
                    MeasureSpec.makeMeasureSpec(it.width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                )
                Logger.v(
                    this,
                    "InAppCbCarousel: Auto-height feature detects height: ${it.measuredHeight}"
                )
                it.measuredHeight.takeIf { h -> h > 0 }
            }.maxOrNull()
            Logger.v(this, "InAppCbCarousel: Max height of content block is: $highestValue")
            highestValue?.let {
                if (viewPager.layoutParams.height != it) {
                    viewPager.layoutParams = viewPager.layoutParams.apply {
                        height = it
                    }
                }
            }
        }
        if (!planned) {
            Logger.w(this, "InAppCbCarousel: Auto-height feature disabled, view is exiting")
            return
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val oldMeasuredHeight = measuredHeight
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val newMeasuredHeight = measuredHeight
        if (oldMeasuredHeight != newMeasuredHeight) {
            viewController.onHeightChanged(newMeasuredHeight)
        }
    }

    private fun collectActivePlaceholderViews(onlyCurrentView: Boolean): List<InAppContentBlockPlaceholderView> {
        val result = mutableListOf<InAppContentBlockPlaceholderView>()
        val innerRecyclerView = viewPager.getChildAt(0)
        if (innerRecyclerView !is RecyclerView) {
            Logger.w(this, "InAppCbCarousel: Auto-height feature disabled, inner view is not a RecyclerView")
            return result
        }
        // Adapter positions are used, they reflect also changes of adapter that are not laid out yet
        // previous
        if (!onlyCurrentView) {
            (innerRecyclerView.findViewHolderForAdapterPosition(
                viewPager.currentItem - 1
            ) as? ContentBlockCarouselViewHolder)?.getContentBlockPlaceholderView()?.let {
                result.add(it)
            }
        }
        // current
        (innerRecyclerView.findViewHolderForAdapterPosition(
            viewPager.currentItem
        ) as? ContentBlockCarouselViewHolder)?.getContentBlockPlaceholderView()?.let {
            result.add(it)
        }
        // next
        if (!onlyCurrentView) {
            (innerRecyclerView.findViewHolderForAdapterPosition(
                viewPager.currentItem + 1
            ) as? ContentBlockCarouselViewHolder)?.getContentBlockPlaceholderView()?.let {
                result.add(it)
            }
        }
        return result
    }

    internal fun openInnerBrowser(url: String?) {
        if (url == null) {
            Logger.e(this, "InAppCbCarousel: Unable to open browser, url is null")
            return
        }
        val tabsSession = customTabsHelper.getSession()
        if (tabsSession == null) {
            Logger.w(this, "InAppCbCarousel: Inner web browser lost session, app session may be closed")
        }
        try {
            CustomTabsIntent.Builder(tabsSession)
                .setShowTitle(true)
                .setInstantAppsEnabled(true)
                .setInitialActivityHeightPx(
                    Resources.getSystem().displayMetrics.heightPixels,
                    CustomTabsIntent.ACTIVITY_HEIGHT_ADJUSTABLE
                )
                .build()
                .launchUrl(context, url.toUri())
        } catch (_: ActivityNotFoundException) {
            Logger.v(this, "InAppCbCarousel: Unable to open instant browser for $url")
            UrlOpener.openUrlExternal(context = context, url = url)
        } catch (e: Exception) {
            Logger.e(this, "InAppCbCarousel: Unable to open instant browser", e)
            UrlOpener.openUrlExternal(context = context, url = url)
        }
    }

    override fun onIntegrationStopped() {
        ensureOnMainThread {
            customTabsHelper.unbindCustomTabsService()
            visibility = GONE
        }
    }
}
