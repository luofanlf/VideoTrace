package com.videotrace.parse.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The validated invocation context for one tool. The orchestrator resolves the task and
 * generation from the current published snapshot; tools never receive a client-supplied ID.
 */
public record AgentToolCall(long taskId, long generation, String question, Map<String, Object> args) {
    public AgentToolCall {
        if (taskId < 0) throw new IllegalArgumentException("taskId 不能为负");
        if (generation < 0) throw new IllegalArgumentException("generation 不能为负");
        question = question == null ? "" : question;
        args = args == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(args));
    }

    public String stringArg(String name) {
        Object value = args.get(name);
        if (!(value instanceof String raw)) throw new IllegalArgumentException("参数 " + name + " 必须是字符串");
        String text = raw.strip();
        if (text.isEmpty()) throw new IllegalArgumentException("参数 " + name + " 不能为空");
        return text;
    }

    public String optionalStringArg(String name) {
        if (!args.containsKey(name) || args.get(name) == null) return null;
        return stringArg(name);
    }

    public boolean hasArg(String name) {
        return args.containsKey(name) && args.get(name) != null;
    }

    public int requiredIntArg(String name, int min, int max) {
        if (!hasArg(name)) throw new IllegalArgumentException("缺少参数 " + name);
        return intArg(name, min, min, max);
    }

    public double requiredDoubleArg(String name, double min, double max) {
        if (!hasArg(name)) throw new IllegalArgumentException("缺少参数 " + name);
        return doubleArg(name, min, min, max);
    }

    public List<String> stringListArg(String name) {
        Object value = args.get(name);
        if (value == null) return List.of();
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("参数 " + name + " 必须是数组");
        if (list.size() > 8) throw new IllegalArgumentException("参数 " + name + " 最多 8 项");
        var result = new ArrayList<String>(list.size());
        for (Object item : list) {
            if (!(item instanceof String text) || text.isBlank())
                throw new IllegalArgumentException("参数 " + name + " 只能包含非空字符串");
            result.add(text.strip());
        }
        return List.copyOf(result);
    }

    public List<Integer> intListArg(String name) {
        Object value = args.get(name);
        if (value == null) return List.of();
        if (!(value instanceof List<?> list)) throw new IllegalArgumentException("参数 " + name + " 必须是数组");
        if (list.size() > 8) throw new IllegalArgumentException("参数 " + name + " 最多 8 项");
        var result = new ArrayList<Integer>(list.size());
        for (Object item : list) {
            if (!(item instanceof Number number) || number.doubleValue() != Math.rint(number.doubleValue()))
                throw new IllegalArgumentException("参数 " + name + " 只能包含整数");
            long integral = number.longValue();
            if (integral < 0 || integral > Integer.MAX_VALUE)
                throw new IllegalArgumentException("参数 " + name + " 包含超出范围的整数");
            result.add((int) integral);
        }
        return List.copyOf(result);
    }

    public int intArg(String name, int fallback, int min, int max) {
        Object value = args.get(name);
        int result = fallback;
        if (value != null) {
            if (!(value instanceof Number number)) throw new IllegalArgumentException("参数 " + name + " 必须是整数");
            double numeric = number.doubleValue();
            if (!Double.isFinite(numeric) || numeric != Math.rint(numeric))
                throw new IllegalArgumentException("参数 " + name + " 必须是整数");
            long integral = number.longValue();
            if (integral < min || integral > max)
                throw new IllegalArgumentException("参数 " + name + " 应在 " + min + "–" + max);
            result = (int) integral;
        }
        if (result < min || result > max)
            throw new IllegalArgumentException("参数 " + name + " 应在 " + min + "–" + max);
        return result;
    }

    public double doubleArg(String name, double fallback, double min, double max) {
        Object value = args.get(name);
        double result = fallback;
        if (value != null) {
            if (!(value instanceof Number number)) throw new IllegalArgumentException("参数 " + name + " 必须是数字");
            result = number.doubleValue();
        }
        if (!Double.isFinite(result) || result < min || result > max)
            throw new IllegalArgumentException("参数 " + name + " 应在 " + min + "–" + max);
        return result;
    }

    public AgentToolCall withArgs(Map<String, Object> replacement) {
        return new AgentToolCall(taskId, generation, question, Objects.requireNonNull(replacement, "replacement"));
    }
}
