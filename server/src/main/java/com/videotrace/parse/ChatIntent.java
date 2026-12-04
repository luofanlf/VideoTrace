package com.videotrace.parse;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

final class ChatIntent {
    // Each complete clause must be conversational. A greeting before a video question cannot select chat.
    private static final Pattern CLAUSE_BREAK = Pattern.compile("[,，。.!?！？;；、…~\\n]+");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final String CN_END = "[啊呀啦哦喔哈哇呢嘛吧吗么哒呗]*";
    private static final String POLITE = "(?:你好|您好|嗨+|嘿+|哈[喽啰]|在吗|在不在|早(?:安|上好)?|中午好|下午好|晚上好|晚安|再见|拜拜|辛苦了|不客气|谢(?:谢|啦)|多谢|感谢)(?:你|您)?";
    private static final Pattern COURTESY = Pattern.compile(POLITE + CN_END
            + "|(?:谢谢|多谢|感谢)(?:你|您)?(?:刚才|刚刚)?(?:帮(?:我|忙))?(?:的)?(?:回答|解答|讲解|解释|总结|帮助|陪伴)(?:了)?(?:这(?:个|段)|本)?(?:视频|问题)?" + CN_END
            + "|(?:hi|hey|hello)(?: there| videotrace)?|good (?:morning|afternoon|evening|night)|(?:thank you|thanks)(?: so much| a lot| for (?:your |the )?(?:help|answer|summary|explanation))?|bye(?: bye)?|goodbye|see you(?: later)?");
    private static final Pattern CASUAL = Pattern.compile("(?:"
            + "你(?:是(?:谁|什么助手)|叫什么(?:名字)?|是做什么的|会(?:做)?什么|能(?:做什么|帮我做什么)|能干什么|多大了|怎么样|还好|好吗|(?:今天|最近)?在(?:干|忙)什么|吃(?:饭)?了没(?:有)?|(?:最)?喜欢(?:做什么|吃什么|什么(?:颜色|运动|音乐)))"
            + "|(?:你)?(?:今天|最近|这几天)(?:过得|过的|心情|感觉)?(?:怎么样|好吗|好不好|如何)"
            + "|(?:请)?(?:介绍一下你自己|自我介绍(?:一下)?)"
            + "|(?:我(?:今天|最近|现在)?|今天(?:我)?|最近(?:我)?)(?:工作|上班|学习|心情)?(?:感觉|觉得|过得)?(?:有(?:一)?点儿?|有些|真的|特别|非常|不太|太|挺|好|很)?(?:累|疲惫|烦|烦躁|难过|开心|高兴|紧张|焦虑|孤单|无聊|郁闷|不好|好)(?:了)?"
            + "|(?:我(?:今天)?想|你(?:能不能|能|可以)|能不能|可以|能|想|请)?(?:找人|陪我|和我|跟我|跟你|和你|咱们|我们|一起)?(?:随便)?(?:闲聊|聊聊天|聊会儿天|聊一会儿|聊一聊|聊天|聊聊|说说话)(?:天|一会儿?|两句|近况|生活|日常|兴趣爱好|心情|工作|旅行)?"
            + "|(?:能不能|可以|请)?(?:你)?(?:给我|帮我)?(?:讲|说|来|分享)(?:一?个|一则)(?:好笑的|有趣的|搞笑的|冷)?(?:笑话|小故事|脑筋急转弯)|逗我开心|哈{2,}|嘿嘿+|好好笑|太好笑了"
            + ")" + CN_END);
    private static final Pattern CASUAL_EN = Pattern.compile("(?:how are you(?: doing)?|how(?:'s| is) (?:it going|your day)|what(?:'s| is) up|who are you|what can you do|tell me about yourself"
            + "|(?:let's|can we|i(?:'d like| want) to) (?:chat|talk)(?: (?:a bit|for a (?:bit|while)|about (?:life|our day|travel|work)))?|chat with me"
            + "|(?:can you |please )?(?:tell me|give me|share) (?:a|another) (?:funny |short )?(?:joke|story)"
            + "|i(?:'m| am| feel)(?: (?:so|a (?:bit|little)|really|very))? (?:tired|bored|happy|sad|upset|lonely|stressed)(?: today)?|ha(?:ha)+|lol)");
    private static final Pattern CONTINUATION = Pattern.compile("(?:你呢|是吗|真的(?:吗)?|当然|好(?:的|啊|呀)?|再(?:讲|说|来)(?:一?个|一个笑话)|再讲一个故事|换一个|继续(?:说|讲)?|还有呢|然后呢|为什么)" + CN_END
            + "|and you|tell me more|go on|one more|another one|really|sure|yes|why");

    private static final Pattern VIDEO_REFERENCE = Pattern.compile(
            "视频|影片|片中|片尾|片头|画面|屏幕|字幕|镜头|主讲|讲者|讲师|老师(?:说|提|讲|指出)|课程|课[上末]|原(?:话|文|图)|引(?:用|文)|时间[轴戳]|(?:这|那)(?:一)?段(?:语音|录音|声音|演示)"
            + "|第[一二三四五六七八九十0-9]+(?:章|节|分钟|秒)|[0-9]{1,3}:[0-5][0-9]"
            + "|(?:刚才|上轮|上次|之前|前面).{0,6}(?:数字|数据|例子|结论|片段|证据|提到的)"
            + "|(?:总结|梳理|复述|概括)|\\b(?:video|lecture|footage|clip|frame|subtitles?|speaker|timestamp|citations?|summari[sz]e|recap)\\b");
    private static final Pattern FACT_QUESTION = Pattern.compile(
            "什么|怎么|怎样|如何|为何|为什么|谁|几(?:个|块|种|次)|多少|哪(?:里|儿|一|个|种|两|几|些|步|位|项|部分|边|条)|是否|有(?:没|无)|能否|区别|各自|提到|介绍一下|解释|^那.{1,30}呢"
            + "|\\b(?:what|why|when|where|who|which|how|explain|define|compare|describe|list)\\b|^(?:does?|did|is|are|was|were|can|should)\\b");
    // Personal updates and requests for company or inspiration can be open-ended. The model sees only the utterance to disambiguate them.
    private static final Pattern SOCIAL_CONTEXT = Pattern.compile(
            "(?:^|今天|最近|刚刚)(?:我(?:的|想|刚|好|感觉|觉得|心情|今天|最近|下班|上班))|陪我|和我聊|跟我聊|吐槽|给(?:我)?(?:点|些)灵感"
            + "|(?:吃|穿|玩|喝)什么好|(?:去)?哪[里儿](?:玩|逛|吃饭|散步)|(?:做|点|送|买)(?:什么|哪种)(?:菜|饭|礼物|饮品)"
            + "|(?:周末|假期|下班后)(?:怎么(?:过|安排|放松)|有什么好玩)|(?:和|跟)(?:朋友|家人|室友|同事)(?:怎么|如何)?(?:相处|聊天|沟通)"
            + "|(?:我|我的)(?:朋友|家人|同事|室友)|\\b(?:i|my|me|let's|your favorite|we could|for (?:dinner|lunch|breakfast)|(?:relax|unwind) after work)\\b");

    private ChatIntent() {}

    static boolean isSocial(String question, String previousSocialQuestion) {
        if (question == null || question.isBlank()) return false;
        boolean continuing = previousSocialQuestion != null && !previousSocialQuestion.isBlank();
        String normalized = normalize(question);
        boolean hasWords = false;
        for (String part : CLAUSE_BREAK.split(normalized)) {
            String clause = SPACES.matcher(part.strip()).replaceAll(" ");
            if (clause.isEmpty()) continue;
            hasWords = true;
            if (COURTESY.matcher(clause).matches() || CASUAL.matcher(clause).matches() || CASUAL_EN.matcher(clause).matches()) continue;
            if (!(continuing && CONTINUATION.matcher(clause).matches())) return false;
        }
        return hasWords;
    }

    static boolean needsSemanticCheck(String question, boolean hasVideoHistory, boolean previousWasSocial) {
        if (question == null || question.isBlank()) return false;
        String text = normalize(question);
        if (VIDEO_REFERENCE.matcher(text).find() || RetrievalRoute.requestsMediaAnalysis(text)) return false;
        if (hasVideoHistory && !previousWasSocial && !SOCIAL_CONTEXT.matcher(text).find() && QuestionResolver.isFollowUp(text, "previous")) return false;
        // Check each clause so that a separate personal remark cannot disguise a request for facts.
        for (String part : CLAUSE_BREAK.split(text)) {
            String clause = part.strip();
            if (COURTESY.matcher(clause).matches() || CASUAL.matcher(clause).matches() || CASUAL_EN.matcher(clause).matches()) continue;
            if (FACT_QUESTION.matcher(clause).find() && !SOCIAL_CONTEXT.matcher(clause).find()) return false;
        }
        return true;
    }

    private static String normalize(String question) {
        return Normalizer.normalize(question, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('’', '\'');
    }
}
