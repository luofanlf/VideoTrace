package com.videotrace.parse;

import java.util.regex.Pattern;

final class QuestionResolver {
    private static final Pattern NEW_TOPIC = Pattern.compile("^(?:换(?:个|一个)?(?:话题|问题)|另(?:外|一个)问题|新(?:的)?(?:问题|话题)|先不说|不谈)");
    private static final Pattern RETURN_TARGET = Pattern.compile("^(?:(?:请|现在|我们|咱们|先|再)\\s*)*"
            + "(?:回到|回(?:过)?头(?:来)?(?:再)?(?:看看|看))\\s*([^，,。？！?!：:；;]{1,80})");
    private static final Pattern TARGET_PREFIX = Pattern.compile("^(?:刚才|刚刚|之前|先前|前面|上面|当时|"
            + "(?:第[0-9一二三四五六七八九十]+|上一|前一|另一)(?:个|种|组|项|段)?|"
            + "(?:这|那)(?:一)?(?:个|种|组|项|段|些|里|儿)?|(?:提|讲|说|聊|讨论|介绍|提及)(?:到|过)?的?)+");
    private static final Pattern GENERIC_TARGET = Pattern.compile("^(?:例子|案例|话题|问题|方法|数字|资料|"
            + "数据|实验|概念|部分|步骤|地方|片段|东西|内容|说法|模型|它|这|那)(?:$|[里中的呢吧是再请怎还具])");
    private static final Pattern BOUND_OBJECT = Pattern.compile("((?:把|将)(?!它|这|那|刚才|刚刚|之前|上轮|上一轮)"
            + "[^，,。?!？！;；]{2,32}?(?:对|用|让|使|把|将|给))它");
    private static final Pattern SCENE_ANCHOR = Pattern.compile("讲到|说到|介绍|演示|讨论|展示|切换到|出现|打开|播放|"
            + "[0-9]{1,4}[:：][0-9]{2}|第[0-9一二三四五六七八九十]+(?:章|节|分|秒)");
    private static final Pattern LOCATED_OBJECT = Pattern.compile("((?:画面|屏幕|黑板|幻灯片|图表|图中|图片)(?:的)?"
            + "(?:左|右|上方|下方|中央|中间|顶部|底部)[^，,。?!？！;；]{0,32}?)(?:这|那)个");
    private static final Pattern FIRST_TURN = Pattern.compile("(?:第一轮|首轮|第一问)(?:我|你|聊|讨论|谈|提|问|说|对话|的[问答])"
            + "|(?:我们|咱们|我|你|回到|还记得)(?:在)?(?:最早|最初|第一轮|首轮|第一问)"
            + "|(?:最早|最初|第一轮|首轮|第一问).{0,6}?(?:我们|咱们|我问|你答|聊过|讨论过|提过|问过|那个|那项|那组)");
    private static final Pattern FOLLOW_UP = Pattern.compile("刚才|刚刚|上面|前面|上(?:一)?轮|前一个|上一(?:个|条)|这两者|那两者|(?<!其)它|继续|还有呢|这(?:个|些)(?!视频|片子|讲座|课程)|那(?:个|些)|这(?:一点|部分|里|两章)|那(?:一点|部分|里|两章)");
    private static final Pattern FOLLOW_UP_CLAUSE = Pattern.compile("^那[^，,。.!！?？；;呢]{1,32}呢(?:$|[，,。.!！?？；;])");
    private static final Pattern ELLIPSIS = Pattern.compile("(?:为什么(?:呢)?|然后(?:呢)?|再然后呢|具体(?:呢|点|一点)|举个例子|有例子吗|再举个例子|有什么区别|有什么不同|还(?:有|有吗|有什么)|还有别的吗|还有哪些|再说说|能展开(?:说说)?吗)");
    private static final Pattern END_PUNCTUATION = Pattern.compile("[？?！!。…\\s]+$");

    private QuestionResolver() {}

    static boolean isFollowUp(String current, String previousQuestion) {
        if (previousQuestion == null || previousQuestion.isBlank() || current == null || current.isBlank()) return false;
        String question = END_PUNCTUATION.matcher(current.strip()).replaceFirst("");
        if (NEW_TOPIC.matcher(question).find()) return false;
        if (refersToFirstTurn(question)) return true;
        // “分析刚才上传的视频” identifies the current video, even after a question about a particular timestamp.
        if (RetrievalRoute.requestsMediaAnalysis(RetrievalRoute.normalize(question))) return false;
        var target = RETURN_TARGET.matcher(question);
        if (target.find()) {
            String subject = TARGET_PREFIX.matcher(target.group(1).strip()).replaceFirst("").strip();
            if (subject.length() >= 2 && !GENERIC_TARGET.matcher(subject).find()) return false;
        }
        // Remove only locally resolved pronouns. Other references in the same question may still need the previous turn.
        String references = BOUND_OBJECT.matcher(question).replaceAll("$1");
        if (SCENE_ANCHOR.matcher(question).find()) references = LOCATED_OBJECT.matcher(references).replaceAll("$1");
        return FOLLOW_UP.matcher(references).find() || FOLLOW_UP_CLAUSE.matcher(question).find()
                || ELLIPSIS.matcher(question).matches();
    }

    static boolean refersToFirstTurn(String question) {
        return question != null && FIRST_TURN.matcher(question).find();
    }

    static String retrievalQuery(String current, String previousQuestion) {
        if (current == null) return "";
        // The previous topic is already available as recalled evidence when the user moves to another section.
        if (RetrievalRoute.shiftsScope(current)) return current.strip();
        return isFollowUp(current, previousQuestion) ? previousQuestion.strip() + " " + current.strip() : current.strip();
    }
}
