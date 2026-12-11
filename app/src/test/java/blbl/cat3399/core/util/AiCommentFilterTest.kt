package blbl.cat3399.core.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiCommentFilterTest {
    @Test
    fun personaNamesAreSuspected() {
        assertTrue(AiCommentFilter.isSuspected("DeepSeek大肥鱼", "随便说点什么"))
        assertTrue(AiCommentFilter.isSuspected("欧鲸鲸", "随便说点什么"))
    }

    @Test
    fun personaSelfReferenceInBody() {
        assertTrue(AiCommentFilter.isSuspected("路人", "本鱼觉得这个视频不错哈哈"))
        assertFalse(AiCommentFilter.isSuspected("路人", "本鱼"))
    }

    @Test
    fun aiSelfIntroduction() {
        assertTrue(AiCommentFilter.isSuspected("路人", "你好，我是一个人工智能语言模型"))
        assertTrue(AiCommentFilter.isSuspected("路人", "作为一个AI助手，我觉得"))
        assertTrue(AiCommentFilter.isSuspected("路人", "回复 @某人 : 作为人工智能，我不能"))
    }

    @Test
    fun normalCommentsPass() {
        assertFalse(AiCommentFilter.isSuspected("路人甲", "这个视频讲得真好，收藏了"))
        assertFalse(AiCommentFilter.isSuspected("", "作为观众，我觉得还行"))
        assertFalse(AiCommentFilter.isSuspected("AI科技观察", "我就是做 AI 的，这条不太对"))
    }
}
