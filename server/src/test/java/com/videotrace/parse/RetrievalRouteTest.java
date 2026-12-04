package com.videotrace.parse;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

class RetrievalRouteTest {
    @ParameterizedTest
    @CsvSource({
            "整场访谈的主线是什么？,GLOBAL_SUMMARY",
            "总结一下这节课,GLOBAL_SUMMARY",
            "概括一下,GLOBAL_SUMMARY",
            "这段访谈有哪些重点？,GLOBAL_SUMMARY",
            "我的视频有啥内容,GLOBAL_SUMMARY",
            "我上传的视频有啥,GLOBAL_SUMMARY",
            "这个视频里面都有什么？,GLOBAL_SUMMARY",
            "我上传的视频的内容是什么？,GLOBAL_SUMMARY",
            "这个视频是关于什么的？,GLOBAL_SUMMARY",
            "分析一下这段视频,GLOBAL_SUMMARY",
            "可以帮我解读一下我刚才上传的视频吗？,GLOBAL_SUMMARY",
            "这个短片，麻烦你简单描述一下。,GLOBAL_SUMMARY",
            "请对这段视频的整体内容做个分析,GLOBAL_SUMMARY",
            "Could you please analyze this video?,GLOBAL_SUMMARY",
            "分析这段视频里的人物动作,CHAPTERS",
            "帮我分析这段视频的第二章,CHAPTERS",
            "如何用 AI 分析这段视频？,CHAPTERS",
            "分析一下这段视频，找出讲者用错的公式,CHAPTERS",
            "Analyze this video for signs of damage,CHAPTERS",
            "What's in my uploaded video?,GLOBAL_SUMMARY",
            "What is this video about?,GLOBAL_SUMMARY",
            "视频里有什么颜色的工具？,CHAPTERS",
            "这个视频有什么优缺点？,CHAPTERS",
            "第一章的内容是什么？,CHAPTERS",
            "What is this video saying about pricing?,CHAPTERS",
            "请列出这堂课的三个核心要点,GLOBAL_SUMMARY",
            "比较前两章的设计目标,CROSS_CHAPTER",
            "第1章的假设与第3章的结果是否一致？,CROSS_CHAPTER",
            "第1章的假设能解释第1章的结果吗？,CHAPTERS",
            "这节课第二章有哪些重点？,CHAPTERS",
            "请总结第一章和第三章的异同,CROSS_CHAPTER",
            "把开场提出的问题和结尾的答复联系起来,CROSS_CHAPTER",
            "播种和收割的两个案例各自用了什么工具？,CROSS_CHAPTER",
            "请归纳这一节的两个实验,CHAPTERS",
            "同一章的两个实验各自消耗多少水？,CHAPTERS",
            "把刚才那个实验接到后面的产品验证，验收用了什么指标？,CROSS_CHAPTER",
            "从前面讨论的路线转向另一章节的实际行程，发生了什么？,CROSS_CHAPTER",
            "将前面的观点联系到下一节的结论，两者能相互印证吗？,CROSS_CHAPTER",
            "把前面的水稻品种衔接到后面的生态政策，二者是否冲突？,CROSS_CHAPTER",
            "从前面的航线规划接到另一章的旅行账单，如何计算费用？,CROSS_CHAPTER",
            "从前面的插头接到后面的插座，演示时用了什么工具？,CHAPTERS",
            "同一章内，从前面讨论的误差转到后面的测试时用了什么假设？,CHAPTERS",
            "请把前面的插头接到后面的插座，演示时用了什么工具？,CHAPTERS",
            "把刚才这个样品转到柜子后面时用了什么工具？,CHAPTERS",
            "刚才这个例子里的温差怎么算？,CHAPTERS",
            "传感器何时启用？误差有多大？,CHAPTERS",
            "课程里收割机有多宽？,CHAPTERS"
    })
    void classifiesTheScopeOfTheRequest(String question, RetrievalRoute expected) {
        assertEquals(expected, RetrievalRoute.intent(RetrievalRoute.normalize(question)));
    }

    @Test void comparesNamedTopicsOnlyWhenNoChapterContainsAllOfThem() {
        var outline = List.of(
                new VideoChapter(0, 0, 60, "播种", "", List.of(), List.of("冬小麦", "土壤")),
                new VideoChapter(1, 60, 120, "采样", "", List.of(), List.of("土壤", "PH值")));
        assertTrue(namedComparison("冬小麦和ＰＨ值有什么联系？", outline));
        assertFalse(namedComparison("土壤和PH值有什么联系？", outline));
        assertFalse(namedComparison("冬小麦和土壤有什么联系？", outline));
        assertFalse(namedComparison("冬小麦的PH值是多少？", outline));
        assertFalse(namedComparison("第一章里的冬小麦和PH值有什么联系？", outline));
    }

    private static boolean namedComparison(String question, List<VideoChapter> outline) {
        return RetrievalRoute.comparesDifferentChapters(RetrievalRoute.normalize(question), outline);
    }
}
