package blbl.cat3399.feature.story

import android.content.Intent
import android.util.TypedValue
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import blbl.cat3399.R
import blbl.cat3399.core.api.video.app.AppStoryApi
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.databinding.FragmentStoryBinding
import blbl.cat3399.databinding.ItemStoryCardBinding
import blbl.cat3399.feature.player.PlayerActivity
import blbl.cat3399.feature.player.PlayerPlaylistItem
import blbl.cat3399.feature.player.PlayerPlaylistStore
import blbl.cat3399.feature.player.VideoCardPlaylistPage
import blbl.cat3399.feature.player.buildFreshVideoCardPlaylistContinuation
import blbl.cat3399.core.image.ImageLoader
import blbl.cat3399.core.model.VideoCard
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.util.Format
import kotlinx.coroutines.launch

/**
 * 首页「短视频」：竖屏一屏一条，上下翻页。
 * 点卡片进播放器（竖屏视频在播放器里按原始比例显示）。
 */
class StoryFragment : Fragment() {
    private var _binding: FragmentStoryBinding? = null
    private val binding get() = _binding!!

    private val items = ArrayList<AppStoryApi.StoryItem>()
    private val seen = HashSet<String>()
    private val adapter = StoryAdapter(items, { BiliClient.prefs.storyCardTextSize }) { openPlayer(it) }

    private var loading = false
    private var nextDisplayId = 1
    private var loadedOnce = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentStoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.pager.adapter = adapter
        binding.pager.orientation = ViewPager2.ORIENTATION_VERTICAL
        binding.pager.offscreenPageLimit = 1
        binding.pager.registerOnPageChangeCallback(
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (position >= items.size - 2) loadMore()
                }
            },
        )
        binding.tvState.setOnClickListener { loadMore(force = true) }
        loadMore(force = true)
    }

    private fun loadMore(force: Boolean = false) {
        if (loading) return
        if (!force && loadedOnce && nextDisplayId > MAX_PAGES) return
        loading = true
        if (!loadedOnce) {
            binding.tvState.visibility = View.VISIBLE
            binding.tvState.text = getString(R.string.story_loading)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                // 接口每页只给 4 条且各页之间有重叠，一页全是看过的就继续往后要，
                // 否则 display_id 会卡在原地，滑到第 5 条就再也刷不出来。
                var fresh: List<AppStoryApi.StoryItem> = emptyList()
                var attempts = 0
                while (fresh.isEmpty() && attempts < FETCH_ATTEMPTS && nextDisplayId <= MAX_PAGES) {
                    attempts++
                    val requestId = nextDisplayId++
                    fresh = AppStoryApi.feed(requestId).filter { seen.add(it.bvid) }
                }
                if (fresh.isNotEmpty()) {
                    val start = items.size
                    items.addAll(fresh)
                    adapter.notifyItemRangeInserted(start, fresh.size)
                }
                loadedOnce = true
                when {
                    items.isEmpty() -> {
                        binding.tvState.visibility = View.VISIBLE
                        binding.tvState.text = getString(R.string.story_empty)
                    }
                    else -> binding.tvState.visibility = View.GONE
                }
            } catch (t: Throwable) {
                AppLog.w(TAG, "load story failed", t)
                if (items.isEmpty()) {
                    binding.tvState.visibility = View.VISIBLE
                    binding.tvState.text = getString(R.string.story_error)
                }
            } finally {
                loading = false
            }
        }
    }

    private fun openPlayer(item: AppStoryApi.StoryItem) {
        val position = items.indexOfFirst { it.bvid == item.bvid }.coerceAtLeast(0)
        val playlist = items.map { it.toPlaylistItem() }
        val cards = items.map { it.toVideoCard() }
        // 播放器里的列表是一次性快照，续页交给 continuation，往下滑到列表末尾时会继续取新的一条，
        // 否则打开时的 5 条刷完就到底了。
        val continuation =
            buildFreshVideoCardPlaylistContinuation(
                seedCards = cards,
                nextCursor = nextDisplayId,
                hasMore = nextDisplayId <= MAX_PAGES,
                playlistItemFactory = { it.storyPlaylistItem() },
            ) { cursor ->
                val result = runCatching { AppStoryApi.feed(cursor) }
                val fetched = result.getOrNull().orEmpty()
                val ok = result.isSuccess && cursor < MAX_PAGES
                VideoCardPlaylistPage(
                    cards = fetched.map { it.toVideoCard() },
                    nextCursor = cursor + 1,
                    hasMore = ok,
                    canAdvance = ok,
                )
            }
        val token =
            PlayerPlaylistStore.put(
                playlist,
                index = position,
                source = "Story",
                uiCards = cards,
                continuation = continuation,
            )
        val intent =
            Intent(requireContext(), PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_BVID, item.bvid)
                .putExtra(PlayerActivity.EXTRA_PLAYLIST_TOKEN, token)
                .putExtra(PlayerActivity.EXTRA_PLAYLIST_INDEX, position)
                .putExtra(PlayerActivity.EXTRA_STORY_AUTONEXT, true)
        if (item.cid > 0L) intent.putExtra(PlayerActivity.EXTRA_CID, item.cid)
        startActivity(intent)
    }

    private fun AppStoryApi.StoryItem.toVideoCard(): VideoCard =
        VideoCard(
            bvid = bvid,
            cid = cid.takeIf { it > 0L },
            aid = aid.takeIf { it > 0L },
            title = title,
            coverUrl = cover,
            durationSec = durationSec.toInt(),
            ownerName = uname,
            ownerFace = null,
            view = viewCount.takeIf { it > 0L },
            danmaku = danmakuCount.takeIf { it > 0L },
            pubDate = pubdateSec.takeIf { it > 0L },
            pubDateText = null,
        )

    private fun AppStoryApi.StoryItem.toPlaylistItem(): PlayerPlaylistItem =
        PlayerPlaylistItem(
            bvid = bvid,
            cid = cid.takeIf { it > 0L },
            aid = aid.takeIf { it > 0L },
            title = title,
        )

    private fun VideoCard.storyPlaylistItem(): PlayerPlaylistItem =
        PlayerPlaylistItem(
            bvid = bvid,
            cid = cid?.takeIf { it > 0L },
            aid = aid?.takeIf { it > 0L },
            title = title,
        )

    override fun onResume() {
        super.onResume()
        adapter.notifyDataSetChanged()
    }

    override fun onDestroyView() {
        binding.pager.adapter = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val TAG = "StoryFragment"
        private const val MAX_PAGES = 50
        private const val FETCH_ATTEMPTS = 4

        fun newInstance(): StoryFragment = StoryFragment()
    }
}

private class StoryAdapter(
    private val items: List<AppStoryApi.StoryItem>,
    private val textSizeProvider: () -> Int,
    private val onClick: (AppStoryApi.StoryItem) -> Unit,
) : RecyclerView.Adapter<StoryAdapter.Vh>() {
    class Vh(val binding: ItemStoryCardBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Vh =
        Vh(ItemStoryCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Vh, position: Int) {
        val item = items[position]
        val b = holder.binding
        ImageLoader.loadInto(b.ivCover, item.cover)
        b.tvTitle.text = item.title
        b.tvUname.text = item.uname
        b.tvLike.text = formatCount(item.likeCount)
        b.tvDuration.text = formatDuration(item.durationSec)
        b.tvStats.text = buildStatsText(item)
        applyTextSize(b, textSizeProvider())
        b.root.setOnClickListener { onClick(item) }
    }

    private fun applyTextSize(b: ItemStoryCardBinding, base: Int) {
        val title = (base + 2).coerceAtLeast(12)
        val duration = (base - 1).coerceAtLeast(10)
        b.tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, title.toFloat())
        b.tvUname.setTextSize(TypedValue.COMPLEX_UNIT_SP, base.toFloat())
        b.tvStats.setTextSize(TypedValue.COMPLEX_UNIT_SP, base.toFloat())
        b.tvLike.setTextSize(TypedValue.COMPLEX_UNIT_SP, base.toFloat())
        b.tvDuration.setTextSize(TypedValue.COMPLEX_UNIT_SP, duration.toFloat())
    }

    private fun buildStatsText(item: AppStoryApi.StoryItem): String {
        val parts = ArrayList<String>(3)
        if (item.viewCount > 0L) parts += "${formatCount(item.viewCount)}播放"
        if (item.danmakuCount > 0L) parts += "${formatCount(item.danmakuCount)}弹幕"
        if (item.pubdateSec > 0L) parts += Format.pubDateText(item.pubdateSec)
        return parts.joinToString(" · ")
    }

    private fun formatCount(value: Long): String =
        when {
            value >= 100_000_000L -> String.format("%.1f亿", value / 100_000_000.0)
            value >= 10_000L -> String.format("%.1f万", value / 10_000.0)
            else -> value.toString()
        }

    private fun formatDuration(sec: Long): String {
        if (sec <= 0L) return ""
        val m = sec / 60
        val s = sec % 60
        return if (m >= 60) String.format("%d:%02d:%02d", m / 60, m % 60, s) else String.format("%02d:%02d", m, s)
    }

    @Suppress("unused")
    private fun TextView.setTextOrHide(text: CharSequence) {
        if (text.isBlank()) visibility = View.GONE else {
            visibility = View.VISIBLE
            this.text = text
        }
    }
}
