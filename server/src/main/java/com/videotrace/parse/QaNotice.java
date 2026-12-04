package com.videotrace.parse;

import java.util.regex.Pattern;

/** The two published no-answer messages can themselves be the subject of a conversation turn. */
enum QaNotice {
    NO_SEGMENTS("未找到相关片段。", "(?:未|没有|没)找到相关(?:的)?片段",
            "这句话表示，当时的检索没有为那个问题找到可以引用的视频片段。想看整体内容，可以问“这段视频主要讲了什么”；想找某处细节，可以给我一个时间点。"),
    INSUFFICIENT("现有材料不足以回答。", "(?:现有)?(?:材料|证据)不足(?:以回答)?",
            "这句话表示，已有的视频片段不足以确认你问的细节。有大致时间或记得的一句原话，可以告诉我，我可以据此再找。");

    private static final Pattern PUNCTUATION = Pattern.compile("[\\s，,。.!！?？:：‘’“”「」『』\"'（）()]+");
    private static final String MEANING = "(?:是|指|指的是)?(?:什么|啥)(?:意思|含义)|(?:是)?(?:怎么|咋)回事";
    private static final String ASK = "(?:请问|麻烦问一下)?";
    private static final String PREFIX = "(?:(?:你|系统)?(?:刚才|刚刚|上次)?(?:说|回复|回答|显示|提示)(?:的)?)?";
    private static final String END = "(?:啊|呀|呢|吗|嘛|么|了)*";
    private static final Pattern ABOUT_LAST = Pattern.compile(ASK
            + "(?:(?:你(?:刚才|刚刚)?(?:说|回复)的)?(?:这|那|它|上一)?(?:个|条|句)?(?:提示|话|回答|回复)?"
            + "(?:" + MEANING + ")|为(?:什么|啥)(?:会这样|没找到)?|(?:能|可以)?(?:再)?解释一下)" + END);

    final String message;
    final String explanation;
    private final Pattern quotedQuestion;

    QaNotice(String message, String aliases, String explanation) {
        this.message = message;
        this.explanation = explanation;
        quotedQuestion = Pattern.compile(ASK + "(?:" + PREFIX + aliases + "(?:这(?:个提示|句话))?(?:" + MEANING + ")"
                + "|(?:为什么|为啥|怎么)(?:会|一直)?" + PREFIX + aliases
                + "|(?:请)?解释(?:一下)?" + PREFIX + aliases + "(?:这(?:个提示|句话))?)" + END);
    }

    static QaNotice askedAbout(String question, String lastAnswer) {
        String text = PUNCTUATION.matcher(question).replaceAll("");
        for (QaNotice notice : values()) {
            if (notice.quotedQuestion.matcher(text).matches()) return notice;
        }
        if (lastAnswer != null && ABOUT_LAST.matcher(text).matches()) {
            // Visual verification can append a second line after a standard no-answer message.
            String firstLine = lastAnswer.lines().findFirst().orElse("");
            for (QaNotice notice : values()) {
                if (firstLine.equals(notice.message)) return notice;
            }
        }
        return null;
    }
}
