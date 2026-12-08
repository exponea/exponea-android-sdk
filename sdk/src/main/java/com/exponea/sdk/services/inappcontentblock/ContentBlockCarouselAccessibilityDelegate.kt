package com.exponea.sdk.services.inappcontentblock

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CollectionInfoCompat

/**
 * Carousel shows content blocks by pages of ViewPager2, but count and positions of these pages differ from
 * content blocks (see `ContentBlockCarouselAdapter`) and ViewPager2 would report them to accessibility services.
 * So carousel view takes the role of pager for accessibility services by this delegate and ViewPager2 is hidden
 * for them. Carousel view describes itself as collection of content blocks, scrolls between them
 * and it is the source of events of ViewPager2, with index and count of content blocks.
 */
internal class ContentBlockCarouselAccessibilityDelegate(
    private val viewController: ContentBlockCarouselViewController
) : AccessibilityDelegateCompat() {

    companion object {
        /**
         * Class name that ViewPager2 reports; accessibility services recognize pager by it.
         */
        const val PAGER_CLASS_NAME = "androidx.viewpager.widget.ViewPager"
    }

    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
        super.onInitializeAccessibilityNodeInfo(host, info)
        val count = viewController.getShownCount()
        info.className = PAGER_CLASS_NAME
        // same shape as ViewPager2 reports for horizontal pages
        info.setCollectionInfo(
            CollectionInfoCompat.obtain(0, count, false, CollectionInfoCompat.SELECTION_MODE_NONE)
        )
        if (count > 1) {
            info.isScrollable = true
            info.addAction(AccessibilityActionCompat.ACTION_SCROLL_FORWARD)
            info.addAction(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD)
        }
    }

    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
        if (viewController.getShownCount() > 1) {
            when (action) {
                AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> {
                    viewController.scrollToNext()
                    return true
                }
                AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> {
                    viewController.scrollToPrevious()
                    return true
                }
            }
        }
        return super.performAccessibilityAction(host, action, args)
    }

    override fun onRequestSendAccessibilityEvent(
        host: ViewGroup,
        child: View,
        event: AccessibilityEvent
    ): Boolean {
        // ViewPager2 marks own events (scroll, change of page) by its class name and reports positions of pages
        // by them. ViewPager2 is hidden for accessibility services, so its events would be ignored;
        // carousel view becomes their source. Events of page content (WebView) have another class name.
        if (event.className?.toString() == child.accessibilityClassName?.toString()) {
            val adapter = viewController.contentBlockCarouselAdapter
            event.setSource(host)
            event.className = PAGER_CLASS_NAME
            if (event.itemCount >= 0) {
                event.itemCount = viewController.getShownCount()
            }
            if (event.fromIndex >= 0) {
                event.fromIndex = adapter.getDataIndex(event.fromIndex)
            }
            if (event.toIndex >= 0) {
                event.toIndex = adapter.getDataIndex(event.toIndex)
            }
        }
        return super.onRequestSendAccessibilityEvent(host, child, event)
    }
}
