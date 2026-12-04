package com.videotrace.parse;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatIntentTest {
    @Test void helpWithAnAnswerNoticeChecksTheWholeQuestionAndTheAdjacentAnswer() {
        for (String q : List.of("未找到相关片段是啥意思", "你刚才说“未找到相关片段。”是什么意思？", "为什么显示未找到相关片段？"))
            assertEquals(QaNotice.NO_SEGMENTS,QaNotice.askedAbout(q,null),q);
        assertEquals(QaNotice.INSUFFICIENT,QaNotice.askedAbout("为什么说材料不足？",null));
        String previous = QaNotice.INSUFFICIENT.message + "\n没有可回看的相关画面。";
        for (String q : List.of("啥意思？", "上一条提示是什么意思？", "能解释一下吗？", "为什么？"))
            assertEquals(QaNotice.INSUFFICIENT,QaNotice.askedAbout(q,previous),q);
        assertNull(QaNotice.askedAbout("啥意思？","讲者演示了叠加。"));
        for (String q : List.of("00:12 的‘未找到相关片段’是啥意思？", "老师说‘材料不足’是什么意思？",
                "未找到相关片段是什么意思？再帮我总结一下视频。", "视频里那个词是什么意思？"))
            assertNull(QaNotice.askedAbout(q,previous),q);
    }

    @Test void standaloneSocialClausesCoverGreetingsConversationAndRequests() {
        for (String message : List.of("你好！", "哈喽～", "谢谢你总结这个视频。", "晚安", "你是谁？", "请介绍一下你自己。",
                "最近怎么样？", "你能做什么？", "你喜欢吃什么？", "我今天有点累，陪我聊聊天吧", "我最近心情不太好。",
                "你能陪我聊聊吗？", "我想跟你聊聊旅行。", "可以给我讲个笑话吗？", "哈哈哈，太好笑了！",
                "Hello! How are you?", "Thanks for the summary!", "What can you do?", "I’m a bit stressed today.", "Tell me a joke."))
            assertTrue(ChatIntent.isSocial(message, null), message);
    }

    @Test void aGreetingOrSocialPrefixNeverSwallowsTheRestOfAQuestion() {
        for (String message : List.of("你好，这个视频讲了什么？", "你好你能总结一下吗？", "谢谢，那刚才那个数字呢？",
                "谢谢你，帮我总结这个视频。", "陪我聊聊视频中老师对这个问题的看法", "说个视频里出现过的笑话。",
                "我今天有点累，00:07 老师讲了什么？", "老师今天心情好吗？", "你知道这一章谁讲的吗？",
                "Tell me a joke from the lecture.", "Hi! Is that circle blue?", "What is an encoder?")) {
            assertFalse(ChatIntent.isSocial(message, null), message);
            assertFalse(ChatIntent.isSocial(message, "陪我聊聊天吧"), message);
        }
    }

    @Test void openEndedCasualMessagesGoToTheSemanticRouter() {
        for (String message : List.of("下班路上遇到一只特别黏人的小猫。", "能不能陪我吐槽一下老板？", "室友刚把我的外卖吃了，笑死。",
                "午饭吃什么好，给点灵感", "周末去哪里玩好？", "晚上做什么菜好？", "节日送什么礼物合适？",
                "怎么和同事沟通比较好？", "How can I unwind after work?", "What should we make for dinner?",
                "My friend got a promotion and I’m so happy for her!")) {
            assertFalse(ChatIntent.isSocial(message, null), message);
            assertTrue(ChatIntent.needsSemanticCheck(message, false, false), message);
            assertTrue(ChatIntent.needsSemanticCheck(message, true, false), message);
        }
    }

    @Test void knownVideoRequestsAndFactualClausesNeverPayForSemanticRouting() {
        for (String message : List.of("谢谢，那刚才那个数字呢？", "我今天有点累，请总结一下。", "能不能陪我聊聊视频里的笑话？",
                "你好，矩阵转置是什么？", "00:07", "What is a neural network?", "Hi! Is that circle blue?",
                "请梳理重点", "那 LayerNorm 呢？", "视频中提到周末去哪里玩？", "晚上做什么菜好？00:12 给了什么建议？",
                "节日送什么礼物合适，另外矩阵怎么转置？")) {
            assertFalse(ChatIntent.needsSemanticCheck(message, true, false), message);
            assertFalse(ChatIntent.needsSemanticCheck(message, true, true), message);
        }
        assertFalse(ChatIntent.needsSemanticCheck("接着讲刚才那个。", true, false));
    }

    @Test void ambiguousShortRepliesOnlyContinueAnAdjacentSocialTurn() {
        for (String message : List.of("再来一个！", "然后呢？", "你呢？", "Tell me more!")) {
            assertTrue(ChatIntent.isSocial(message, "讲一个笑话"), message);
            assertFalse(ChatIntent.isSocial(message, null), message);
        }
        assertFalse(ChatIntent.isSocial("", null));
        assertFalse(ChatIntent.isSocial("？！", "你好"));
    }
}
