package com.exponea.sdk.services.inappcontentblock

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RelativeLayout
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CollectionItemInfoCompat
import androidx.recyclerview.widget.RecyclerView
import com.exponea.sdk.Exponea
import com.exponea.sdk.models.InAppContentBlock
import com.exponea.sdk.models.InAppContentBlockPlaceholderConfiguration
import com.exponea.sdk.util.Logger
import com.exponea.sdk.util.ensureOnMainThread
import com.exponea.sdk.view.InAppContentBlockPlaceholderView
import kotlin.math.abs

/**
 * Infinite-loop behaviour: for 2 and more content blocks, adapter exposes a fixed window of `LOOP_WINDOW_SIZE` pages
 * around the shown content block, that is always at `LOOP_CENTER_POSITION`:
 * If ContentBlocks data = <A, B, C> and A is shown
 * Then pages are = <..., B, C, A, B, C, ...>
 * After carousel settles on another page, window is moved by `recenter`: pages that left the window are removed
 * on one side and new pages are added on the other side. Pages that stay in window keep their view holders,
 * so rendered content is never replaced. Wrap from last to first content block (and vice versa) is then
 * the same move as between any other pages.
 * Only `PRELOADED_PAGES` around the shown page are rendered, other pages of window are just positions to scroll to.
 * When list is empty or has only single item -> Infinite-loop behaviour is turned off.
 */
internal class ContentBlockCarouselAdapter(
    private val placeholderId: String,
    private val onPlaceholderCreated: (InAppContentBlockPlaceholderView) -> Unit
) : RecyclerView.Adapter<ContentBlockCarouselViewHolder>() {

    companion object {
        /**
         * Count of pages before and after the shown content block. Carousel is able to scroll over them
         * without a stop; window is moved back around the shown content block when carousel stops.
         */
        const val LOOP_WINDOW_RADIUS = 10
        const val LOOP_CENTER_POSITION = LOOP_WINDOW_RADIUS
        const val LOOP_WINDOW_SIZE = 2 * LOOP_WINDOW_RADIUS + 1

        /**
         * Count of pages before and after the shown content block, that are rendered in advance.
         */
        const val PRELOADED_PAGES = 2
    }

    /**
     * Content blocks in same order as they are loaded by `updateData` method.
     */
    private var contentBlocks: List<InAppContentBlock> = emptyList()

    /**
     * Index of content block shown by page at `LOOP_CENTER_POSITION`, used only for Infinite-loop.
     */
    private var centerIndex = 0

    /**
     * Data and RecyclerView notification has to be updated together on main thread,
     * otherwise RecyclerView may detect inconsistency between item count and its state.
     */
    fun updateData(newData: List<InAppContentBlock>) = ensureOnMainThread {
        val oldItemCount = itemCount
        val shownContentBlockId = contentBlocks.getOrNull(if (isLooped()) centerIndex else 0)?.id
        contentBlocks = newData.toList()
        // shown content block stays on its page if possible, so it is not rendered again
        centerIndex = contentBlocks.indexOfFirst { it.id == shownContentBlockId }.coerceAtLeast(0)
        when {
            itemCount == oldItemCount -> {
                // no page is added nor removed
            }
            oldItemCount == 1 && isLooped() -> {
                // the only page becomes the shown page of loop
                notifyItemRangeInserted(0, LOOP_CENTER_POSITION)
                notifyItemRangeInserted(LOOP_CENTER_POSITION + 1, LOOP_WINDOW_RADIUS)
            }
            oldItemCount == LOOP_WINDOW_SIZE && itemCount == 1 -> {
                // the shown page of loop becomes the only page
                notifyItemRangeRemoved(LOOP_CENTER_POSITION + 1, LOOP_WINDOW_RADIUS)
                notifyItemRangeRemoved(0, LOOP_CENTER_POSITION)
            }
            else -> {
                @Suppress("NotifyDataSetChanged")
                notifyDataSetChanged()
                return@ensureOnMainThread
            }
        }
        notifyPagesRebound()
    }

    /**
     * Removes content block. If it is the shown one, its neighbour takes its place: page of previous content block,
     * or of next one if the first content block is removed. That page is rendered already and it is only moved,
     * so content block shown after removal is not rendered again; other pages keep their content blocks too.
     */
    fun removeItem(contentBlock: InAppContentBlock) = ensureOnMainThread {
        val removedIndex = contentBlocks.indexOfFirst { it.id == contentBlock.id }
        val remainingData = contentBlocks.filter { it.id != contentBlock.id }
        if (!isLooped() || removedIndex != centerIndex) {
            updateData(remainingData)
            return@ensureOnMainThread
        }
        contentBlocks = remainingData
        if (remainingData.size == 1) {
            // both neighbours show the remaining content block, page before the removed one is kept as the only page
            centerIndex = 0
            notifyItemRangeRemoved(LOOP_CENTER_POSITION, LOOP_WINDOW_RADIUS + 1)
            notifyItemRangeRemoved(0, LOOP_CENTER_POSITION - 1)
        } else {
            notifyItemRemoved(LOOP_CENTER_POSITION)
            if (removedIndex > 0) {
                // page of previous content block moves to place of removed one
                centerIndex = removedIndex - 1
                notifyItemInserted(0)
            } else {
                // page of next content block moves to place of removed one
                centerIndex = 0
                notifyItemInserted(itemCount - 1)
            }
        }
        notifyPagesRebound()
    }

    /**
     * Pages are rebound in place and page with unchanged content is skipped by `updateContent`,
     * so only page that shows another content block (or another content of it) is rendered again.
     */
    private fun notifyPagesRebound() {
        notifyItemRangeChanged(0, itemCount)
    }

    fun getLoadedData(): List<InAppContentBlock> {
        return contentBlocks
    }

    fun isLooped(): Boolean = contentBlocks.size > 1

    /**
     * Returns index of content block shown by page at given position, -1 if there is no content block.
     */
    fun getDataIndex(position: Int): Int {
        return when {
            contentBlocks.isEmpty() -> -1
            isLooped() -> (centerIndex + position - LOOP_CENTER_POSITION).mod(contentBlocks.size)
            else -> position
        }
    }

    /**
     * Moves window of pages to show content block at `dataIndex`; nearest page that shows it already is used.
     * Returns position of page that shows it.
     */
    fun centerOn(dataIndex: Int): Int {
        if (!isLooped()) {
            return dataIndex
        }
        val count = contentBlocks.size
        var shift = (dataIndex - centerIndex).mod(count)
        if (shift > count / 2) {
            // page before the shown one is closer
            shift -= count
        }
        if (abs(shift) <= LOOP_WINDOW_RADIUS) {
            recenter(LOOP_CENTER_POSITION + shift)
        } else {
            // no page of window shows this content block
            centerIndex = dataIndex.mod(count)
            notifyPagesRebound()
        }
        return LOOP_CENTER_POSITION
    }

    /**
     * Moves window of pages, so page at `position` becomes page at `LOOP_CENTER_POSITION`.
     * Pages between them keep their view holders and are not rebound.
     */
    fun recenter(position: Int) {
        val shift = position - LOOP_CENTER_POSITION
        if (!isLooped() || shift == 0) {
            return
        }
        centerIndex = (centerIndex + shift).mod(contentBlocks.size)
        if (shift > 0) {
            notifyItemRangeRemoved(0, shift)
            notifyItemRangeInserted(itemCount - shift, shift)
        } else {
            notifyItemRangeRemoved(itemCount + shift, -shift)
            notifyItemRangeInserted(0, -shift)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ContentBlockCarouselViewHolder {
        val holder = ContentBlockCarouselViewHolder.newInstance(
            placeholderId,
            onPlaceholderCreated,
            parent.context
        )
        // RecyclerView describes page by its position for accessibility services. It invokes delegate of page
        // after that, so position is replaced by index of content block here.
        ViewCompat.setAccessibilityDelegate(holder.itemView, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val position = holder.adapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    info.setCollectionItemInfo(
                        CollectionItemInfoCompat.obtain(0, 1, getDataIndex(position), 1, false, false)
                    )
                }
            }
        })
        return holder
    }

    override fun onBindViewHolder(holder: ContentBlockCarouselViewHolder, position: Int) {
        holder.updateContent(contentBlocks.getOrNull(getDataIndex(position)))
    }

    override fun onViewAttachedToWindow(holder: ContentBlockCarouselViewHolder) {
        super.onViewAttachedToWindow(holder)
        val view = holder.getContentBlockPlaceholderView()
        view?.htmlContainer?.onResume()
        view?.refreshContent()
    }

    override fun onViewDetachedFromWindow(holder: ContentBlockCarouselViewHolder) {
        val view = holder.getContentBlockPlaceholderView()
        view?.htmlContainer?.onPause()
        // Clear rendered state before holder reuse to avoid stale content flashes after rebind.
        view?.resetContent()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: ContentBlockCarouselViewHolder) {
        // Recycled holder must not keep previous assignment, it could be rendered for another position.
        holder.clearContent()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = if (isLooped()) LOOP_WINDOW_SIZE else contentBlocks.size

    fun getItem(position: Int): InAppContentBlock? {
        return contentBlocks.getOrNull(position)
    }

    fun getLoadedDataCount(): Int {
        return contentBlocks.size
    }
}

internal class ContentBlockCarouselViewHolder(
    private val contentBlockLoader: SingleContentBlockLoader,
    itemView: View
) : RecyclerView.ViewHolder(itemView) {

    companion object {
        @JvmStatic
        fun newInstance(
            placeholderId: String,
            onPlaceholderCreated: (InAppContentBlockPlaceholderView) -> Unit,
            context: Context
        ): ContentBlockCarouselViewHolder {
            val contentBlockLoader = SingleContentBlockLoader()
            val placeholderWrapper = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val placeholderView = Exponea.getComponent()?.inAppContentBlockManager?.getPlaceholderView(
                placeholderId,
                contentBlockLoader,
                context,
                InAppContentBlockPlaceholderConfiguration(true)
            )?.apply {
                setLayoutParams(
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                placeholderWrapper.addView(this)
                onPlaceholderCreated(this)
            }
            if (placeholderView == null) {
                Logger.e(this, "InAppCbCarousel: Placeholder View has not been created successfully")
            }
            return ContentBlockCarouselViewHolder(
                contentBlockLoader,
                placeholderWrapper
            )
        }
    }

    fun updateContent(contentBlock: InAppContentBlock?) {
        val currentContentBlock = contentBlockLoader.assignedContentBlock
        if (currentContentBlock?.id == contentBlock?.id &&
            currentContentBlock?.htmlContent == contentBlock?.htmlContent) {
            // View holder shows same InAppContentBlock with same content, do nothing
            return
        }
        contentBlockLoader.assignedContentBlock = contentBlock
        contentBlock?.let {
            InAppContentBlockTiming.log(
                contentBlockId = it.id,
                source = InAppContentBlockTiming.RequestSource.CAROUSEL_ITEM_BOUND,
                contentBlockName = it.name
            )
        }
        val placeholderView = getContentBlockPlaceholderView()
        // Only load if already attached; if not, onViewAttachedToWindow will trigger the load
        // when the page actually becomes visible, preventing tile allocation for off-screen WebViews.
        if (placeholderView != null && placeholderView.isAttachedToWindow) {
            placeholderView.refreshContent()
        } else {
            Logger.w(this, "InAppCbCarousel: View was not created properly, unable to update content")
        }
    }

    fun clearContent() {
        contentBlockLoader.assignedContentBlock = null
        getContentBlockPlaceholderView()?.let {
            // invalidates render of previous block that may be still posted to main thread
            it.controller.cleanUp()
            it.resetContent()
        }
    }

    fun getContentBlockPlaceholderView(): InAppContentBlockPlaceholderView? {
        return (itemView as LinearLayout).getChildAt(0) as? InAppContentBlockPlaceholderView
    }
}
