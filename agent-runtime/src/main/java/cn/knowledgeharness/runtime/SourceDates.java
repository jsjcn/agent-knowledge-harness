package cn.knowledgeharness.runtime;

import cn.knowledgeharness.retrieval.SearchModel.Evidence;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.regex.Pattern;

final class SourceDates {

    private static final Pattern DATE = Pattern.compile(
            "(?<![0-9])([0-9]{4})\\s*(?:[-/]|年)\\s*([0-9]{1,2})(?![0-9])(?:\\s*(?:[-/]|月)\\s*([0-9]{1,2})(?![0-9]))?");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])(?:19|20|21)[0-9]{2}\\s*年");
    private static final Pattern FULL_DATE = Pattern.compile("([0-9]{4})\\s*[-/年]\\s*([0-9]{1,2})\\s*[-/月]\\s*([0-9]{1,2})\\s*[日号]?");
    private static final Pattern EXACT_DATE = Pattern.compile("(?<![0-9])(?:[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}"
            + "(?::[0-9]{2}(?:\\.[0-9]{1,9})?)?(?:Z|[+-][0-9]{2}:[0-9]{2})|"
            + FULL_DATE.pattern() + ")(?![0-9T])");
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

    private SourceDates() {
    }

    static boolean mentionsDate(String text) {
        return YEAR.matcher(text).find() || DATE.matcher(text).find();
    }

    static OffsetDateTime explicitDate(String text, String originalQuestion) {
        if (text == null || text.length() > 40 || !originalQuestion.contains(text)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException notTimestamp) {
            var date = FULL_DATE.matcher(text.strip());
            if (!date.matches()) return null;
            try {
                return LocalDate.of(Integer.parseInt(date.group(1)), Integer.parseInt(date.group(2)),
                        Integer.parseInt(date.group(3))).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime();
            } catch (DateTimeException invalid) {
                return null;
            }
        }
    }

    static OffsetDateTime singleExactDate(String question) {
        var dates = new HashSet<OffsetDateTime>();
        var matches = EXACT_DATE.matcher(question);
        while (matches.find()) {
            var parsed = explicitDate(matches.group().strip(), question);
            if (parsed != null) dates.add(parsed);
        }
        return dates.size() == 1 ? dates.stream().findFirst().orElseThrow() : null;
    }

    /** Date mentions are ordering hints. Whether they describe an event is decided against the source text. */
    static LocalDate latestDate(Evidence evidence, LocalDate asOf) {
        var mentions = DATE.matcher(evidence.title() + "\n" + evidence.content());
        LocalDate latest = LocalDate.MIN;
        while (mentions.find()) {
            try {
                var date = LocalDate.of(Integer.parseInt(mentions.group(1)), Integer.parseInt(mentions.group(2)),
                        mentions.group(3) == null ? 1 : Integer.parseInt(mentions.group(3)));
                if (date.isAfter(latest) && !date.isAfter(asOf)) {
                    latest = date;
                }
            } catch (DateTimeException invalidDate) {
                // An invalid date mention supplies no ordering signal.
            }
        }
        return latest;
    }
}
