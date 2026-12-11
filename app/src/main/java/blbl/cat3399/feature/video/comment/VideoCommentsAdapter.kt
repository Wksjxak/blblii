package blbl.cat3399.feature.video.comment

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import blbl.cat3399.R
import blbl.cat3399.core.emote.EmoteSpannable
import blbl.cat3399.core.image.ImageLoader
import blbl.cat3399.core.image.ImageUrl
import blbl.cat3399.core.note.NoteImageRepository
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.prefs.AppPrefs
import blbl.cat3399.core.ui.cloneInUserScale
import blbl.cat3399.core.util.AiCommentFilter
import blbl.cat3399.core.util.Format
import blbl.cat3399.databinding.ItemPlayerCommentBinding

internal class VideoCommentsAdapter(
    private val expandedRpids: MutableSet<Long>,
    private val onClick: (VideoCommentItem) -> Unit,
    private val onTouchClick: (VideoCommentItem) -> Unit = {},
    private val onPictureClick: (VideoCommentItem, Int) -> Unit,
    private val onLongClick: (VideoCommentItem) -> Boolean = { false },
    /** 字号覆写：动态评论区用它自己的字号，不影响视频评论区全局设置 */
    private val textSizeSpOverride: Float? = null,
) : RecyclerView.Adapter<VideoCommentsAdapter.Vh>() {
    private val aiExpandedRpids = HashSet<Long>()
    private val items = ArrayList<VideoCommentItem>()
    private val requestedNotePictures = HashSet<Long>()

    init {
        setHasStableIds(true)
    }

    fun invalidateSizing() {
        if (itemCount <= 0) return
        notifyItemRangeChanged(0, itemCount)
    }

    private fun visible(list: List<VideoCommentItem>): List<VideoCommentItem> {
        if (BiliClient.prefs.commentAiFilterMode != AppPrefs.COMMENT_AI_FILTER_HIDE) return list
        return list.filterNot { AiCommentFilter.isSuspected(it.userName, it.message) }
    }

    fun setItems(list: List<VideoCommentItem>) {
        items.clear()
        items.addAll(visible(list))
        requestedNotePictures.clear()
        notifyDataSetChanged()
    }

    fun appendItems(list: List<VideoCommentItem>) {
        if (list.isEmpty()) return
        val extra = visible(list)
        if (extra.isEmpty()) return
        val start = items.size
        items.addAll(extra)
        notifyItemRangeInserted(start, extra.size)
    }

    fun updatePictures(rpid: Long, pictures: List<VideoCommentPicture>) {
        if (pictures.isEmpty()) return
        val idx = items.indexOfFirst { it.rpid == rpid }
        if (idx !in items.indices) return
        val current = items[idx]
        if (current.pictures == pictures) return
        items[idx] = current.copy(pictures = pictures)
        notifyItemChanged(idx)
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].key.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Vh {
        val binding =
            ItemPlayerCommentBinding.inflate(
                LayoutInflater.from(parent.context).cloneInUserScale(parent.context),
                parent,
                false,
            )
        return Vh(binding)
    }

    override fun onBindViewHolder(holder: Vh, position: Int) {
        val item = items[position]
        maybeRequestNotePictures(item)
        val aiFolded =
            BiliClient.prefs.commentAiFilterMode == AppPrefs.COMMENT_AI_FILTER_FOLD &&
                !aiExpandedRpids.contains(item.rpid) &&
                AiCommentFilter.isSuspected(item.userName, item.message)
        holder.bind(
            item = item,
            isExpanded = expandedRpids.contains(item.rpid),
            aiFolded = aiFolded,
            onUnfoldAi = { rpid ->
                if (!aiExpandedRpids.add(rpid)) return@bind
                val pos = holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: position
                notifyItemChanged(pos)
            },
            onExpand = { rpid ->
                if (!expandedRpids.add(rpid)) return@bind
                val pos =
                    holder.bindingAdapterPosition
                        .takeIf { it != RecyclerView.NO_POSITION }
                        ?: position
                notifyItemChanged(pos)
                // After the item grows, make sure the expanded comment is scrolled into view.
                holder.itemView.post {
                    val rv = holder.itemView.parent as? RecyclerView ?: return@post
                    (rv.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(pos, 0)
                }
            },
            onClick = onClick,
            onTouchClick = onTouchClick,
            onPictureClick = onPictureClick,
            onLongClick = onLongClick,
            textSizeSpOverride = textSizeSpOverride,
        )
    }

    private fun maybeRequestNotePictures(item: VideoCommentItem) {
        if (item.pictures.isNotEmpty()) return
        if (item.noteCvid <= 0L) return
        if (!requestedNotePictures.add(item.rpid)) return
        NoteImageRepository.load(item.noteCvid) { images ->
            updatePictures(
                item.rpid,
                images.map { it.toVideoCommentPicture() },
            )
        }
    }

    class Vh(private val binding: ItemPlayerCommentBinding) : RecyclerView.ViewHolder(binding.root) {
        private var boundRpid: Long = 0L
        private var rootClickFromTouch = false
        private var boundExpanded = false
        private var expandHandler: (Long) -> Unit = {}

        init {
            // 不用一次性的 post 判断，改为每次布局变化后重新检查是否真的被截断，
            // 这样长文本在首次布局、回收复用、字号变化后都能稳定出现「展开」。
            binding.tvMessage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                refreshExpandHint()
            }
            binding.tvExpand.setOnClickListener {
                val rpid = boundRpid
                if (rpid == 0L || boundExpanded) return@setOnClickListener
                expandHere(rpid)
            }
        }

        private fun expandHere(rpid: Long) {
            boundExpanded = true
            binding.tvMessage.maxLines = Int.MAX_VALUE
            binding.tvMessage.ellipsize = null
            binding.tvExpand.visibility = View.GONE
            expandHandler(rpid)
        }

        private fun refreshExpandHint() {
            if (boundRpid == 0L || boundExpanded) {
                binding.tvExpand.visibility = View.GONE
                return
            }
            binding.tvExpand.visibility = if (isMessageEllipsized(binding.tvMessage)) View.VISIBLE else View.GONE
        }

        fun bind(
            item: VideoCommentItem,
            isExpanded: Boolean,
            aiFolded: Boolean = false,
            onUnfoldAi: (Long) -> Unit = {},
            onExpand: (Long) -> Unit,
            onClick: (VideoCommentItem) -> Unit,
            onTouchClick: (VideoCommentItem) -> Unit,
            onPictureClick: (VideoCommentItem, Int) -> Unit,
            onLongClick: (VideoCommentItem) -> Boolean,
            textSizeSpOverride: Float?,
        ) {
            boundRpid = item.rpid
            rootClickFromTouch = false
            boundExpanded = isExpanded
            expandHandler = onExpand
            val ctx = binding.root.context
            val previewUserColor = ContextCompat.getColor(ctx, R.color.blbl_blue)
            binding.root.setCardBackgroundColor(ContextCompat.getColor(ctx, android.R.color.black))

            binding.tvContextTag.text = item.contextTag.orEmpty()
            binding.tvContextTag.visibility = if (item.contextTag.isNullOrBlank()) View.GONE else View.VISIBLE

            binding.tvUser.text = item.userName.ifBlank { "-" }
            binding.viewUserLevel.bind(
                level = item.userLevel,
                isSeniorMember = item.isSeniorMember,
            )
            binding.tvUpBadge.visibility = if (item.isUp) View.VISIBLE else View.GONE
            binding.tvTime.text = Format.pubDateText(item.ctimeSec)
            val hasLikes = item.likeCount > 0L
            binding.ivLike.visibility = if (hasLikes) View.VISIBLE else View.GONE
            binding.tvLike.text = if (hasLikes) Format.count(item.likeCount) else ""
            binding.tvLike.visibility = if (hasLikes) View.VISIBLE else View.GONE
            binding.tvMessage.maxLines = if (isExpanded) Int.MAX_VALUE else 6
            // Explicitly toggle ellipsize so a recycled TextView doesn't keep a stale
            // ellipsized layout after maxLines changes.
            binding.tvMessage.ellipsize = if (isExpanded) null else TextUtils.TruncateAt.END
            val commentTextSize = textSizeSpOverride ?: BiliClient.prefs.commentTextSizeSp
            binding.tvMessage.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, commentTextSize)
            // 同一评论卡内的用户名 / 时间 / 点赞 / 「查看全部回复」也跟着评论字号走，
            // 元信息比正文略小 2sp，避免整卡字号一样显得呆板
            val metaTextSize = (commentTextSize - 2f).coerceAtLeast(10f)
            binding.tvUser.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, commentTextSize)
            binding.tvTime.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metaTextSize)
            binding.tvLike.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metaTextSize)
            binding.tvContextTag.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metaTextSize)
            binding.tvReply.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metaTextSize)
            val blankFallback = if (item.pictures.isNotEmpty() || item.noteCvid > 0L) "" else "-"
            EmoteSpannable.setText(binding.tvMessage, item.message, item.emotes, blankFallback = blankFallback)
            // 评论里出现 BV 号时染蓝；聚焦整张卡双击（OK / 鼠标）跳到对应视频
            blbl.cat3399.core.util.BvLinkify.installClickable(
                binding.tvMessage,
                item.message,
                linkColor = 0xFF9FD6FF.toInt(),
            )
            if (aiFolded) {
                // 疑似 AI 评论：整卡收成一行提示，点一下才展开原文，避免直接抹掉别人的楼层。
                binding.tvMessage.maxLines = 1
                binding.tvMessage.ellipsize = TextUtils.TruncateAt.END
                binding.tvMessage.setTextColor(0xFF9AA0A6.toInt())
                binding.tvMessage.text = "疑似 AI 评论，点一下展开"
                binding.tvExpand.visibility = View.GONE
                binding.rowReplyPreview.visibility = View.GONE
                binding.rowPictures.visibility = View.GONE
                binding.rowMeta.visibility = View.GONE
                binding.root.setOnClickListener {
                    rootClickFromTouch = false
                    onUnfoldAi(item.rpid)
                }
                return
            }
            binding.tvMessage.setTextColor(
                ContextCompat.getColor(ctx, android.R.color.primary_text_dark),
            )
            updateExpandHint(itemRpid = item.rpid, isExpanded = isExpanded)
            bindPictures(item, onPictureClick)

            run {
                val previews = item.replyPreviews.take(2)
                if (previews.isNotEmpty()) {
                    binding.rowReplyPreview.visibility = View.VISIBLE
                    bindReplyPreviewText(binding.tvReplyPreview1, previews[0], previewUserColor, commentTextSize)
                    if (previews.size >= 2) {
                        bindReplyPreviewText(binding.tvReplyPreview2, previews[1], previewUserColor, commentTextSize)
                        binding.tvReplyPreview2.visibility = View.VISIBLE
                    } else {
                        binding.tvReplyPreview2.text = ""
                        binding.tvReplyPreview2.visibility = View.GONE
                    }
                } else {
                    binding.rowReplyPreview.visibility = View.GONE
                    binding.tvReplyPreview1.text = ""
                    binding.tvReplyPreview2.text = ""
                    binding.tvReplyPreview2.visibility = View.GONE
                }
            }

            if (item.canOpenThread && item.replyCount > 0) {
                val rc = Format.count(item.replyCount.toLong())
                val hasPictures = item.pictures.isNotEmpty() || item.noteCvid > 0L
                binding.tvReply.text =
                    if (hasPictures) {
                        "长按查看全部 $rc 条回复"
                    } else {
                        "查看全部 $rc 条回复"
                    }
                binding.tvReply.visibility = View.VISIBLE
                binding.rowMeta.visibility = View.VISIBLE
            } else {
                binding.tvReply.text = ""
                binding.tvReply.visibility = View.GONE
                binding.rowMeta.visibility = View.GONE
            }

            ImageLoader.loadInto(binding.ivAvatar, ImageUrl.avatar(item.avatarUrl))

            binding.root.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> rootClickFromTouch = true
                    MotionEvent.ACTION_CANCEL -> rootClickFromTouch = false
                }
                false
            }
            binding.root.setOnClickListener {
                val wasTouch = rootClickFromTouch
                rootClickFromTouch = false
                val shouldExpand =
                    !isExpanded &&
                        (isMessageEllipsized(binding.tvMessage) || binding.tvExpand.visibility == View.VISIBLE)
                if (shouldExpand) {
                    expandHere(item.rpid)
                } else if (wasTouch) {
                    onTouchClick(item)
                } else {
                    onClick(item)
                }
            }
            binding.root.setOnLongClickListener {
                onLongClick(item)
            }
        }

        private fun updateExpandHint(itemRpid: Long, isExpanded: Boolean) {
            boundRpid = itemRpid
            boundExpanded = isExpanded
            binding.tvExpand.visibility = View.GONE
            if (isExpanded) return
            // 首帧补一次检查，后续由 addOnLayoutChangeListener 持续修正。
            binding.tvMessage.post {
                if (boundRpid == itemRpid) refreshExpandHint()
            }
        }

        private fun isMessageEllipsized(view: TextView): Boolean {
            val layout = view.layout ?: return false
            val max = view.maxLines
            if (max > 0 && layout.lineCount > max) return true
            val last = layout.lineCount - 1
            if (last < 0) return false
            return layout.getEllipsisCount(last) > 0
        }

        private fun bindPictures(
            item: VideoCommentItem,
            onPictureClick: (VideoCommentItem, Int) -> Unit,
        ) {
            val pictures = item.pictures.take(3).filter { it.url.isNotBlank() }
            if (pictures.isEmpty()) {
                binding.rowPictures.visibility = View.GONE
                ImageLoader.loadInto(binding.ivPicture1, null)
                ImageLoader.loadInto(binding.ivPicture2, null)
                ImageLoader.loadInto(binding.ivPicture3, null)
                binding.ivPicture1.visibility = View.GONE
                binding.ivPicture2.visibility = View.GONE
                binding.ivPicture3.visibility = View.GONE
                binding.ivPicture1.setOnClickListener(null)
                binding.ivPicture2.setOnClickListener(null)
                binding.ivPicture3.setOnClickListener(null)
                return
            }

            binding.rowPictures.visibility = View.VISIBLE
            val v1 = pictures.getOrNull(0)
            val v2 = pictures.getOrNull(1)
            val v3 = pictures.getOrNull(2)

            if (v1 != null) {
                binding.ivPicture1.visibility = View.VISIBLE
                ImageLoader.loadInto(binding.ivPicture1, ImageUrl.commentThumbnail(v1.url))
                binding.ivPicture1.setOnClickListener { onPictureClick(item, 0) }
            } else {
                binding.ivPicture1.visibility = View.GONE
                ImageLoader.loadInto(binding.ivPicture1, null)
                binding.ivPicture1.setOnClickListener(null)
            }

            if (v2 != null) {
                binding.ivPicture2.visibility = View.VISIBLE
                ImageLoader.loadInto(binding.ivPicture2, ImageUrl.commentThumbnail(v2.url))
                binding.ivPicture2.setOnClickListener { onPictureClick(item, 1) }
            } else {
                binding.ivPicture2.visibility = View.GONE
                ImageLoader.loadInto(binding.ivPicture2, null)
                binding.ivPicture2.setOnClickListener(null)
            }

            if (v3 != null) {
                binding.ivPicture3.visibility = View.VISIBLE
                ImageLoader.loadInto(binding.ivPicture3, ImageUrl.commentThumbnail(v3.url))
                binding.ivPicture3.setOnClickListener { onPictureClick(item, 2) }
            } else {
                binding.ivPicture3.visibility = View.GONE
                ImageLoader.loadInto(binding.ivPicture3, null)
                binding.ivPicture3.setOnClickListener(null)
            }
        }

        private fun bindReplyPreviewText(
            view: android.widget.TextView,
            preview: VideoCommentReplyPreview,
            userColor: Int,
            textSizeSp: Float,
        ) {
            // 预览回复跟随评论字号，否则调大字号后这行还是原来的小字
            view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            val u = preview.userName.ifBlank { "-" }
            val m = preview.message.ifBlank { "-" }
            val s = "$u：$m"
            val ssb = SpannableStringBuilder(s)
            ssb.setSpan(ForegroundColorSpan(userColor), 0, u.length.coerceAtMost(s.length), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            view.setTag(R.id.tag_emote_text_key, s)
            EmoteSpannable.applyEmotes(view, ssb, start = 0, end = ssb.length, emotes = preview.emotes)
            view.setText(ssb, android.widget.TextView.BufferType.SPANNABLE)
        }
    }
}
