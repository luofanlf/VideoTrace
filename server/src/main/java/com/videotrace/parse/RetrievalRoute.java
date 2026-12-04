package com.videotrace.parse;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

enum RetrievalRoute {
    EXPLICIT_TIME, GLOBAL_BASELINE, GLOBAL_SUMMARY, CROSS_CHAPTER, CHAPTERS, GLOBAL_FALLBACK;

    private static final String NUMBER = "[0-9一二三四五六七八九十百两]+";
    private static final String MEDIUM = "(?:视频|短片|影片|片子|课程|课|讲座|演讲|报告|访谈|会议|节目)";
    private static final String SUMMARY = "(?:总结|概括|概述|归纳|梳理|回顾|概览|摘要|概要|提纲|大纲|主线|要点|重点|主要内容|主要观点|核心观点|核心内容|主旨|大意)";
    private static final String GIST = "(?:主要|大致|整体|总体|都)?(?:讲述|讲|说|谈|讨论|介绍)(?:了|的)?(?:些)?(?:什么|是什么|啥|哪些|哪几)";
    private static final Pattern ORDINAL_SECTION = Pattern.compile("第" + NUMBER + "(?:章|节|部分)");
    private static final Pattern MULTIPLE_SECTIONS = Pattern.compile(
            "跨(?:越|不同)?(?:章|节|段落)|(?:不同|多个|各个|(?:前后?|后|这|那)[两三几]个?)(?:章节|章|小节|部分)|"
            + "第" + NUMBER + "(?:章|节|部分)?(?:和|与|及|到|至|、|跟|同|对比)第?" + NUMBER + "(?:章|节|部分)");
    private static final Pattern DISTANT_PARTS = Pattern.compile("(?:开头|开场|片头|前半段).{0,24}(?:结尾|片尾|收尾|后半段)");
    private static final Pattern LOCAL_SCOPE = Pattern.compile(
            "(?:第" + NUMBER + "|这(?:一)?|那(?:一)?|本|当前|同一|最后一)(?:章|节(?!课)|小节|段(?!" + MEDIUM + ")|部分|个?(?:案例|例子|演示|实验))");
    private static final Pattern WHOLE_SCOPE = Pattern.compile(
            "全片|全篇|通篇|全文|全程|全视频|从头到尾|从开头到结尾|(?:整个|整段|整堂|整节|整门|整场|整部|整期)" + MEDIUM);
    private static final Pattern SUMMARY_INTENT = Pattern.compile(SUMMARY + "|" + GIST);
    private static final String LIST_PREFIX = "(?:(?:有)?(?:哪些|哪几[个条项])|" + NUMBER + "[个条项])?(?:核心|主要)?";
    private static final Pattern MEDIUM_OVERVIEW = Pattern.compile(
            MEDIUM + "(?:的)?(?:" + LIST_PREFIX + SUMMARY + "|" + GIST + ")|"
            + SUMMARY + "(?:一下)?(?:这[个段节门场堂份部期次]?|本)?" + MEDIUM + "(?:的内容|的脉络)?[吧吗呢?。!]*$");
    // The object must be generic or omitted. “视频里有什么内容” asks for an overview; “视频里有什么工具” does not.
    private static final Pattern CONTENTS = Pattern.compile(MEDIUM + "(?:(?:里(?:面)?|中|当中|里面的|的)?(?:内容)?"
            + "(?:主要|大致|大概|都)?(?:包含|包括|有|是)(?:些)?(?:什么|啥|哪些)(?:样的)?(?:内容|主题|话题|东西)?"
            + "|(?:主要)?是关于(?:什么|啥)的)[呢啊呀吗吧?。!~]*$");
    private static final Pattern ENGLISH_OVERVIEW = Pattern.compile(
            "\\b(?:what(?:[’']s| is) (?:this|the|my)(?: uploaded)? video (?:mainly )?about"
            + "|what(?:[’']s| is) (?:in|inside) (?:this|the|my)(?: uploaded)? video"
            + "|what does (?:this|the|my)(?: uploaded)? video (?:show|cover))\\b[?!.]*$");
    // Match a complete request so a specific object such as “视频里的动作” keeps its own search scope.
    private static final String REQUEST = "(?:你好,?)?(?:请问|请|麻烦)?(?:你|您)?(?:能不能|可不可以|能否|可以|能)?(?:帮我|帮忙|给我)?";
    private static final String ANALYZE = "(?:简单|简要|大致|详细|整体)?(?:分析|解读|介绍|描述|概述|讲讲|说说)(?:一下|下)?";
    private static final String MEDIA_OBJECT = "(?:我(?:的)?|我们)?(?:(?:刚才|刚刚|刚)?(?:上传|发来|发)的)?"
            + "(?:这|那|本|整)?(?:一)?(?:个|段|部|节|堂|场|期)?"
            + MEDIUM + "(?:的?(?:整体|主要)?内容)?";
    private static final Pattern ANALYZE_MEDIA = Pattern.compile(REQUEST + "(?:" + ANALYZE + MEDIA_OBJECT
            + "|(?:对|把|就)?" + MEDIA_OBJECT + ",?" + REQUEST + "(?:进行|做(?:一?个)?)?" + ANALYZE + ")[吧吗呢啊?。!~]*");
    private static final Pattern ANALYZE_MEDIA_EN = Pattern.compile("(?:(?:can|could|would) you )?(?:please )?"
            + "(?:analy[sz]e|describe|summari[sz]e|explain) (?:this|the|my)(?: uploaded)? (?:video|clip|lecture)"
            + "(?: for me)?[?!.]*");
    private static final Pattern BARE_SUMMARY = Pattern.compile(
            "(?:请|麻烦)?(?:你)?(?:帮我|给我)?(?:做个|做一个|来个)?(?:简要|简单|大致)?"
            + SUMMARY + "(?:一下|一下子)?(?:主要内容|一下重点|重点)?[吧吗呢?。!]*");
    private static final Pattern LINK_TOPICS = Pattern.compile(
            "从[^,。?;:]{1,30}(?:串(?:联)?到|贯穿到)|(?:把|将).{1,32}(?:与|和|到).{1,32}(?:串起来|串联起来|贯穿起来)");
    // A reference to the previous discussion and a distinct destination must both be present.
    private static final String EARLIER_SCOPE = "(?:刚才|刚刚|先前|上文|上一(?:章|节|轮)|开头|开场|前半段|"
            + "前(?:面|文)(?:提|讲|谈|说|分析|讨论|介绍|演示|的(?:观点|案例|例子|定义|实验|方法|结论|部分|内容)))";
    private static final String LATER_SCOPE = "(?:后面|后文|后续|后半段|下文|结尾|片尾|"
            + "(?:下一|另(?:外)?一)个?(?:章|节|段|部分)|第" + NUMBER + "(?:章|节|部分))";
    private static final String TRANSITION = "(?:接到|转(?:到|向|入)|联系(?:到)?|衔接(?:到)?|"
            + "关联(?:到)?|延伸(?:到|至)|过渡(?:到|至)|对照|对比|比较)";
    private static final Pattern SHIFT_SCOPE = Pattern.compile(EARLIER_SCOPE + "[^。?!;]{0,36}" + TRANSITION
            + "(?:了|在)?(?:视频|课程|讲座)?" + LATER_SCOPE);
    // With two unnamed subjects, a discourse verb or an explicit chapter destination distinguishes a topic shift
    // from moving an object from the front of a scene to the back.
    private static final Pattern FROM_EARLIER_TOPIC = Pattern.compile("(?:从|把|将)前(?:面|文)[^。?!;]{1,32}(?:"
            + "(?:联系|衔接|对照|对比|关联|过渡|转向|转入)(?:到|至)?" + LATER_SCOPE + "|"
            + TRANSITION + "(?:后(?:面|续)(?:的)?(?:章|节|段落|部分)|(?:下一|另(?:外)?一)个?(?:章|节|部分)))");
    private static final Pattern WITHIN_SECTION = Pattern.compile("(?:同一|这(?:一)?|本|第" + NUMBER
            + ")(?:个)?(?:章|节|段|部分)(?:范围内|之内|内|中|里)|不跨章");
    private static final Pattern COMPARE = Pattern.compile("对比|比较|结合|联系|区别|差异|异同|共同|分别|各自|各有|各是|串联|串起来");
    private static final Pattern MULTIPLE_EXAMPLES = Pattern.compile(
            "(?:这|那|上述|前后|不同的?)?(?:两|二|三|多|几|各)(?:个|种|次|场|段)?(?:不同的?)?(?:演示|案例|例子|场景|实验|阶段)");

    static String normalize(String question) {
        return Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip();
    }

    static boolean requestsMediaAnalysis(String normalized) {
        return ANALYZE_MEDIA.matcher(normalized.replaceAll("\\s+", "")).matches()
                || ANALYZE_MEDIA_EN.matcher(normalized).matches();
    }

    static boolean shiftsScope(String question) {
        String compact = normalize(question).replaceAll("\\s+", "");
        return (SHIFT_SCOPE.matcher(compact).find() || FROM_EARLIER_TOPIC.matcher(compact).find())
                && !WITHIN_SECTION.matcher(compact).find();
    }

    // An ordinal by itself or merely asking several facts does not set a global scope.
    static RetrievalRoute intent(String normalized) {
        if (requestsMediaAnalysis(normalized)) return GLOBAL_SUMMARY;
        String compact = normalized.replaceAll("\\s+", "");
        if (MULTIPLE_SECTIONS.matcher(compact).find() || ORDINAL_SECTION.matcher(compact).results()
                .map(match -> match.group()).distinct().limit(2).count() == 2) return CROSS_CHAPTER;
        if (shiftsScope(compact)) return CROSS_CHAPTER;
        if (LOCAL_SCOPE.matcher(compact).find()) return CHAPTERS;
        if ((WHOLE_SCOPE.matcher(compact).find() && SUMMARY_INTENT.matcher(compact).find())
                || MEDIUM_OVERVIEW.matcher(compact).find() || CONTENTS.matcher(compact).find()
                || ENGLISH_OVERVIEW.matcher(normalized).find() || BARE_SUMMARY.matcher(compact).matches())
            return GLOBAL_SUMMARY;
        if (DISTANT_PARTS.matcher(compact).find() || LINK_TOPICS.matcher(compact).find()
                || (MULTIPLE_EXAMPLES.matcher(compact).find() && COMPARE.matcher(compact).find()))
            return CROSS_CHAPTER;
        return CHAPTERS;
    }

    // If all named topics can be found in one chapter, keep the ordinary chapter router.
    static boolean comparesDifferentChapters(String normalized, List<VideoChapter> outline) {
        if (outline.size() < 2 || !COMPARE.matcher(normalized).find()
                || LOCAL_SCOPE.matcher(normalized.replaceAll("\\s+", "")).find()) return false;
        var owners = new HashMap<String, Set<Integer>>();
        for (var chapter : outline) {
            Stream.concat(Stream.of(chapter.title()), chapter.keywords().stream())
                    .map(RetrievalRoute::normalize)
                    .filter(term -> term.length() >= 2 && normalized.contains(term))
                    .forEach(term -> owners.computeIfAbsent(term, unused -> new HashSet<>()).add(chapter.index()));
        }
        if (owners.size() < 2) return false;
        var groups = owners.values().iterator();
        var common = new HashSet<>(groups.next());
        groups.forEachRemaining(common::retainAll);
        return common.isEmpty();
    }
}
