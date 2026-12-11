package blbl.cat3399.core.util

/**
 * 评论区「AI 生成 / 人格账号」评论的启发式识别。
 *
 * 依据的是公开可观察的特征（人格昵称、人格自称、AI 自述开场白），不依赖服务端标记：
 * B 站评论接口目前不会返回「这条是 AI 生成」的字段，只能按文本规则近似判断，
 * 所以只用于折叠/隐藏，不改变任何数据本身。
 */
object AiCommentFilter {
    /** 回复前缀，如「回复 @某某 :」。判断正文特征前先剥掉。 */
    private val REPLY_PREFIX = Regex("^\\s*回复\\s*@[^:：]{1,80}?[:：]\\s*")

    /** 人格账号昵称：大肥鱼 / 大肥鲸 / 鲸鱼娘 结尾。 */
    private val PERSONA_NAME = Regex("(?:大肥鱼|大肥鲸|鲸鱼娘|大肥鱼娘|鲸鲸)$")

    /** 人格账号正文自称。 */
    private val PERSONA_BODY = Regex("(?:本鱼|本鲸|本肥鱼|本肥鲸)")

    /** 正文自述 AI 身份的开场白。 */
    private val SELF_CLAIM =
        Regex(
            "^(?:你好[，,！!。.\\s]*)?(?:我是一(?:个|名)|作为一?(?:个|名)?)" +
                "(?:AI|人工智能|语言模型|智能助手|智能体|AI助手|机器人)",
            RegexOption.IGNORE_CASE,
        )

    fun isSuspected(userName: String, message: String): Boolean {
        val name = userName.trim()
        if (name.isNotEmpty() && PERSONA_NAME.containsMatchIn(name)) return true
        val body = REPLY_PREFIX.replace(message.trim(), "").trim()
        if (body.isEmpty()) return false
        if (PERSONA_BODY.containsMatchIn(body) && body.length >= 10) return true
        return SELF_CLAIM.containsMatchIn(body)
    }
}
