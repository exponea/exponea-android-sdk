package com.exponea.sdk.view

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.exponea.sdk.R
import com.exponea.sdk.databinding.MessageInboxDetailBinding
import com.exponea.sdk.util.Logger

class AppInboxDetailView@JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) :
    RelativeLayout(context, attrs, defStyleAttr) {

    public lateinit var pushContainer: RelativeLayout
    public lateinit var actionsContainerView: LinearLayout
    public lateinit var contentView: TextView
    public lateinit var titleView: TextView
    public lateinit var receivedTimeView: TextView
    public lateinit var imageView: ImageView
    public lateinit var htmlContainer: RelativeLayout
    public lateinit var webView: ExponeaWebView
    private val renderProcessRecoveryLimiter = RenderProcessRecoveryLimiter()
    private var htmlContentLoader: ((ExponeaWebView) -> Unit)? = null

    init {
        init()
    }

    private fun init() {
        val viewBinding = MessageInboxDetailBinding.bind(View.inflate(context, R.layout.message_inbox_detail, this))
        // from message_inbox_detail_push.xml
        this.pushContainer = viewBinding.messageDetailPushMode.root
        this.imageView = viewBinding.messageDetailPushMode.messageDetailImage
        this.receivedTimeView = viewBinding.messageDetailPushMode.messageDetailReceivedTime
        this.titleView = viewBinding.messageDetailPushMode.messageDetailTitle
        this.contentView = viewBinding.messageDetailPushMode.messageDetailContent
        this.actionsContainerView = viewBinding.messageDetailPushMode.messageDetailActionsContainer
        // from message_inbox_detail_html.xml
        this.htmlContainer = viewBinding.messageDetailHtmlMode.root
        bindWebView(viewBinding.messageDetailHtmlMode.messageDetailWebview)
        // all modes has to be hidden before usage
        this.pushContainer.visibility = GONE
        this.htmlContainer.visibility = GONE
    }

    private fun bindWebView(target: ExponeaWebView) {
        this.webView = target
        target.setOnRenderProcessGoneCallback { goneWebView, _ ->
            onRenderProcessGone(goneWebView)
        }
    }

    /**
     * Loads HTML content into [webView] by given [loader].
     * Loader is invoked again with new WebView instance if WebView render process is gone.
     */
    internal fun showHtmlContent(loader: (ExponeaWebView) -> Unit) {
        htmlContentLoader = loader
        loader.invoke(webView)
    }

    private fun onRenderProcessGone(goneWebView: ExponeaWebView) {
        // destroyed WebView must not be kept, even if content is not loaded yet or cannot be recovered
        val newWebView = goneWebView.recreateInParent()
        if (newWebView != null) {
            bindWebView(newWebView)
        }
        val loader = htmlContentLoader ?: return
        if (newWebView == null || !renderProcessRecoveryLimiter.tryRecover()) {
            Logger.e(this, "[HTML] WebView render process gone, AppInbox message cannot be shown anymore")
            htmlContentLoader = null
            htmlContainer.visibility = GONE
            return
        }
        Logger.w(this, "[HTML] WebView render process gone, WebView has been recreated")
        loader.invoke(newWebView)
    }
}
