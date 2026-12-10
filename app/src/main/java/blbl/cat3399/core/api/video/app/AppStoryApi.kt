package blbl.cat3399.core.api.video.app

import blbl.cat3399.core.net.AppSigner
import blbl.cat3399.core.net.BiliClient
import org.json.JSONObject

/**
 * 首页「短视频」：B 站竖屏 feed。
 * 接口与 App 端一致（x/v2/feed/index/story），匿名可用，不需要登录。
 */
object AppStoryApi {
    data class StoryItem(
        val bvid: String,
        val aid: Long,
        val cid: Long,
        val cover: String,
        val title: String,
        val uname: String,
        val likeCount: Long,
        val viewCount: Long,
        val danmakuCount: Long,
        val pubdateSec: Long,
        val durationSec: Long,
    )

    private const val STORY_URL = "https://app.bilibili.com/x/v2/feed/index/story"

    private const val APP_USER_AGENT =
        "Mozilla/5.0 BiliDroid/2.2.0 (bbcallen@gmail.com) os/android model/2505DRP06G mobi_app/android_hd build/2020100 channel/yingyongbao innerVer/2020100 osVer/15 network/2"

    suspend fun feed(displayId: Int): List<StoryItem> {
        val params =
            AppSigner.signQuery(
                mapOf(
                    "display_id" to displayId.coerceAtLeast(1).toString(),
                    "ps" to "20",
                    "qn" to "32",
                    "fnval" to "4048",
                    "fnver" to "0",
                    "fourk" to "1",
                    "force_host" to "0",
                ),
            )
        val url = BiliClient.withQuery(STORY_URL, params)
        val json =
            BiliClient.getJson(
                url = url,
                headers =
                    mapOf(
                        "User-Agent" to APP_USER_AGENT,
                        "Referer" to "https://app.bilibili.com",
                        "X-Blbl-Skip-Origin" to "1",
                    ),
                noCookies = true,
            )
        return parseItems(json)
    }

    internal fun parseItems(json: JSONObject): List<StoryItem> {
        val raw = json.optJSONObject("data")?.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<StoryItem>(raw.length())
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            val bvid = item.optString("bvid").trim()
            if (bvid.isBlank()) continue
            val args = item.optJSONObject("player_args")
            out.add(
                StoryItem(
                    bvid = bvid,
                    aid = args?.optLong("aid", 0L)?.takeIf { it > 0L } ?: item.optLong("id", 0L),
                    cid = args?.optLong("cid", 0L) ?: 0L,
                    cover = item.optString("cover"),
                    title = item.optString("title"),
                    uname = item.optJSONObject("owner")?.optString("name").orEmpty(),
                    likeCount = item.optJSONObject("stat")?.optLong("like", 0L) ?: 0L,
                    viewCount = item.optJSONObject("stat")?.optLong("view", 0L) ?: 0L,
                    danmakuCount = item.optJSONObject("stat")?.optLong("danmaku", 0L) ?: 0L,
                    pubdateSec = item.optLong("pubdate", 0L),
                    durationSec = parseDuration(item.optString("duration")),
                ),
            )
        }
        return out
    }

    private fun parseDuration(text: String): Long {
        val parts = text.trim().split(":")
        return runCatching {
            when (parts.size) {
                1 -> parts[0].toLongOrNull() ?: 0L
                2 -> parts[0].toLong() * 60 + parts[1].toLong()
                3 -> parts[0].toLong() * 3600 + parts[1].toLong() * 60 + parts[2].toLong()
                else -> 0L
            }
        }.getOrDefault(0L)
    }
}
