package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuestionResolverTest {
    private static final String PREVIOUS = "开场使用了哪个比喻？";

    @Test void anaphoraEllipsesAndCrossChapterFollowUpsReuseOnePreviousQuestion() {
        for (String question : List.of("刚才那个比喻后来出现过吗？", "它与结尾的观点有什么关系？", "不是这个，是前一个。",
                "那熵呢？", "那温度呢，具体解释一下计算方式。", "那压力呢？请具体说明。", "为什么？", "然后呢？", "还有呢？", "上面这两者有何区别？", "继续讲")) {
            assertTrue(QuestionResolver.isFollowUp(question, PREVIOUS), question);
            assertEquals(PREVIOUS + " " + question, QuestionResolver.retrievalQuery(question, PREVIOUS));
        }
    }

    @Test void conciseButSelfContainedQuestionsAndTopicChangesDoNotImportHistory() {
        for (String question : List.of("云是什么？", "谁主讲？", "结尾说了什么？", "这个视频有几章？", "有其它因素吗？",
                "换个话题，那压力呢，请介绍一下。", "03:20 讲什么？", "换个话题，这个视频的时长是多少？", "第二章如何定义熵？")) {
            assertFalse(QuestionResolver.isFollowUp(question, PREVIOUS), question);
            assertEquals(question, QuestionResolver.retrievalQuery(question, PREVIOUS));
        }
    }

    @Test void explicitTransitionSearchesForTheNewSubjectWhileRetainingTheFollowUp() {
        String previous = "这个实验是在什么温度下进行的？";
        String transition = "从刚才这个实验接到后面的质量检验，怎么测试耐久性？";
        assertTrue(QuestionResolver.isFollowUp(transition, previous));
        assertEquals(transition, QuestionResolver.retrievalQuery(transition, previous));
        assertEquals(RetrievalRoute.CROSS_CHAPTER, RetrievalRoute.intent(RetrievalRoute.normalize(transition)));

        String local = "同一章内，从前面介绍的方法转向后面的实验时用了什么仪器？";
        assertEquals(previous + " " + local, QuestionResolver.retrievalQuery(local, previous));
        assertEquals(RetrievalRoute.CHAPTERS, RetrievalRoute.intent(RetrievalRoute.normalize(local)));
    }

    @Test void analysisOfTheUploadDropsThePreviousTimestampButAnalysisOfItsDetailsKeepsIt() {
        String previous = "00:08 的画面是什么？";
        for (String question : List.of("分析一下这段视频", "帮我分析一下我刚才上传的那个视频", "那个短片，简单解读一下。")) {
            assertFalse(ChatIntent.needsSemanticCheck(question, true, false), question);
            assertFalse(QuestionResolver.isFollowUp(question, previous), question);
            assertEquals(question, QuestionResolver.retrievalQuery(question, previous));
        }
        String detail = "帮我分析一下刚才那个动作";
        assertEquals(previous + " " + detail, QuestionResolver.retrievalQuery(detail, previous));
    }

    @Test void returnToANamedSubjectStartsAFreshSearchButUnnamedAndFirstTurnReferencesRemainFollowUps() {
        for (String question : List.of("回到第一个葡萄栽培例子，刚才提过的湿度问题是什么？",
                "回过头看风机维护，刚才提到的检查标准是什么？", "回到前面介绍过的河流采样实验，它有哪些步骤？")) {
            assertFalse(QuestionResolver.isFollowUp(question, PREVIOUS), question);
            assertEquals(question, QuestionResolver.retrievalQuery(question, PREVIOUS));
        }
        for (String question : List.of("回到刚才那个例子，里面的数是多少？", "回过头看看刚才那个，它说明什么？",
                "回到第一轮，当时提的指标是什么？", "它呢？")) {
            assertTrue(QuestionResolver.isFollowUp(question, PREVIOUS), question);
            assertEquals(PREVIOUS + " " + question, QuestionResolver.retrievalQuery(question, PREVIOUS));
        }
        assertTrue(QuestionResolver.refersToFirstTurn("回到第一轮，当时提的指标是什么？"));
    }

    @Test void nounsAndSceneLocationsCanResolvePronounsWithinTheSameQuestion() {
        for (String question : List.of("温控结束后，把冷却池中的测温线取出是要对它做什么？",
                "老师讲到扇叶转速时，画面右侧显示的刻度下面那个箭头是什么颜色？")) {
            assertFalse(QuestionResolver.isFollowUp(question, PREVIOUS), question);
            assertEquals(question, QuestionResolver.retrievalQuery(question, PREVIOUS));
        }
        for (String question : List.of("刚才的操作，把温度计取出后要对它做什么？",
                "刚才那个例子里，讲到转速时画面右侧那个图标代表什么？", "它呢？", "画面右侧那个呢？")) {
            assertTrue(QuestionResolver.isFollowUp(question, PREVIOUS), question);
        }
    }

    @Test void emptyHistoryNeverCreatesAReference() {
        assertFalse(QuestionResolver.isFollowUp("还有呢？", null));
        assertFalse(QuestionResolver.isFollowUp("继续", " "));
        assertFalse(QuestionResolver.isFollowUp(" ", PREVIOUS));
        assertEquals("继续", QuestionResolver.retrievalQuery("继续", ""));
    }

    @Test void explicitConversationOriginsDifferFromOrdinaryVideoChronology() {
        for (String s : List.of("第一轮我问过哪项指标？","回到最早提的数字","我们最初聊了什么？")) {
            assertTrue(QuestionResolver.refersToFirstTurn(s));
            assertTrue(QuestionResolver.isFollowUp(s,PREVIOUS));
        }
        assertFalse(QuestionResolver.isFollowUp("视频最早出现在哪一年？",PREVIOUS));
        assertFalse(QuestionResolver.isFollowUp("第一轮比赛胜者是谁？",PREVIOUS));
    }
}
