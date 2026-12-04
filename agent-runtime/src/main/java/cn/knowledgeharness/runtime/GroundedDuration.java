
package cn.knowledgeharness.runtime;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static cn.knowledgeharness.runtime.AnswerModel.*;

final class GroundedDuration {

    private static final Pattern REQUEST = Pattern.compile("几分钟|多少分钟|耗时|间隔多久|隔了多久|用了多久|花了多久|"
            + "是否超时|有没有超时|超时了?吗|\\bhow (?:long|many minutes)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(?:那|所以)?\\s*(?:它|这条(?:记录|告警)?)?\\s*(?:实际|一共|总共)?\\s*"
            + "(?:用了多久|用时多久|耗时多久|花了多久|用了几分钟|隔了多久|间隔多久)[？?。！!]*$");
    private static final Pattern LOCAL_TIMESTAMP = Pattern.compile("\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(?::\\d{2})?");

    private static final Pattern EVIDENCE_TIMESTAMP = Pattern.compile(
            "(?<!\\d)" + LOCAL_TIMESTAMP.pattern() + "(?![\\d:+Z-])");

    private static final Pattern START_LABEL = Pattern.compile(
            "(开始|启动|触发|发起|start|trigger)(?:时间|时刻|at)?[:：]?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern END_LABEL = Pattern.compile(
            "(签收|结束|完成|确认|acknowledged|closed|finished)(?:时间|时刻|at)?[:：]?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern WITHIN_MINUTES = Pattern.compile("(?<!\\d)(\\d{1,6})\\s*分\\s*钟\\s*内");

    record Result(String text, List<Integer> sources) {}
    private record LabeledTime(SourceValue time, String action) {}

    static boolean requested(String question) {
        return REQUEST.matcher(question).find();
    }

    static boolean durationFollowUp(String question) {
        return FOLLOW_UP.matcher(question.strip()).matches();
    }

    static boolean containsTimestamp(String text) {
        return EVIDENCE_TIMESTAMP.matcher(text).find();
    }

    static DurationInputs labeledInputs(String question, List<SourceExcerpt> sources, int recordCount) {
        var starts = new LinkedHashMap<String, LabeledTime>();
        var ends = new LinkedHashMap<String, LabeledTime>();
        for (int i = 0; i < recordCount; i++) {
            for (String line : sources.get(i).text().split("\\R")) {
                var times = EVIDENCE_TIMESTAMP.matcher(line);
                while (times.find()) {
                    String prefix = line.substring(0, times.start()).replaceAll("\\s+", "");
                    for (var label : List.of(START_LABEL, END_LABEL)) {
                        var phrase = label.matcher(prefix);
                        if (phrase.find()) {
                            var value = new SourceValue(i + 1, times.group());
                            (label == START_LABEL ? starts : ends).putIfAbsent(value.value(),
                                    new LabeledTime(value, phrase.group(1)));
                        }
                    }
                }
            }
        }
        if (starts.size() != 1 || ends.size() != 1) return null;
        var start = starts.values().iterator().next();
        var end = ends.values().iterator().next();
        // The label must describe the action the question asks about.
        if (!question.replaceAll("\\s+", "").contains(end.action())) return null;
        var limits = new LinkedHashMap<Integer, MinuteLimit>();
        if (question.contains("超时")) {
            for (int i = recordCount; i < sources.size(); i++) {
                var source = sources.get(i).text();
                if (!source.replaceAll("\\s+", "").contains(end.action())) continue;
                var matches = WITHIN_MINUTES.matcher(source);
                while (matches.find()) {
                    int minutes = Integer.parseInt(matches.group(1));
                    limits.putIfAbsent(minutes, new MinuteLimit(i + 1, minutes));
                }
            }
        }
        return new DurationInputs(start.time(), end.time(), limits.size() == 1 ? limits.values().iterator().next() : null);
    }

    static Optional<Result> calculate(DurationInputs inputs, List<SourceExcerpt> sources) {
        if (inputs == null || inputs.start() == null || inputs.end() == null) return Optional.empty();
        var start = timestamp(inputs.start(), sources);
        var end = timestamp(inputs.end(), sources);
        if (start.isEmpty() || end.isEmpty() || !end.get().isAfter(start.get())) return Optional.empty();

        var span = Duration.between(start.get(), end.get());
        var used = new LinkedHashSet<>(List.of(inputs.start().source(), inputs.end().source()));
        String interval = span.toMinutes() + " 分钟";
        if (span.toSecondsPart() != 0) interval += " " + span.toSecondsPart() + " 秒";
        String text = "从 " + inputs.start().value() + " 到 " + inputs.end().value() + "，相隔 " + interval + "。";
        if (inputs.limit() != null && inputs.limit().minutes() > 0
                && validSource(inputs.limit().source(), sources)
                && Pattern.compile("(?<!\\d)" + inputs.limit().minutes() + "\\s*分\\s*钟")
                     .matcher(sources.get(inputs.limit().source() - 1).text()).find()) {
            long minutes = inputs.limit().minutes();
            used.add(inputs.limit().source());
            text += "时限为 " + minutes + " 分钟" + (span.compareTo(Duration.ofMinutes(minutes)) > 0 ? "，已超时。" : "，未超时。");
        }
        return Optional.of(new Result(text, List.copyOf(used)));
    }

    private static Optional<LocalDateTime> timestamp(SourceValue value, List<SourceExcerpt> sources) {
        if (!validSource(value.source(), sources) || value.value() == null
                || !LOCAL_TIMESTAMP.matcher(value.value()).matches()
                || !Pattern.compile("(?<!\\d)" + Pattern.quote(value.value()) + "(?![\\d:+Z-])")
                    .matcher(sources.get(value.source() - 1).text()).find()) return Optional.empty();
        try {
            return Optional.of(LocalDateTime.parse(value.value().replace(' ', 'T')));
        } catch (DateTimeParseException invalid) {
            return Optional.empty();
        }
    }

    private static boolean validSource(int source, List<SourceExcerpt> sources) {
        return source > 0 && source <= sources.size();
    }
}

