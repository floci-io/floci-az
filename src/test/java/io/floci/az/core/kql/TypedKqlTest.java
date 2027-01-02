package io.floci.az.core.kql;

import io.floci.az.core.kql.KqlTable.Column;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The expected values of the examples are those of the operator's or the function's page in the Kusto docs. */
@DisplayName("TypedKql: Log Analytics queries, their types, names and null rules")
class TypedKqlTest {

    private static final Instant NOW = Instant.parse("2026-03-04T12:00:00Z");

    private static final KqlTable REQUESTS = table(false, """
        Time:datetime, Name:string, Status:int,  Seconds:real, Size:long, Ok:bool,  Props:dynamic
        """,
        row("2026-03-04T10:05:00Z", "home", 200, 0.5, 10, true, Map.of("region", "eu", "tries", 2)),
        row("2026-03-04T10:40:00Z", "cart", 500, 2.25, null, false, Map.of("region", "us")),
        row("2026-03-04T11:10:00Z", "home", 200, null, 30, true, null),
        row("2026-03-03T09:00:00Z", "cart", null, 1.25, 7, null, Map.of("region", "eu")));

    private static final KqlTable OWNERS = table(false, "Name:string, Owner:string, Status:int",
        row("home", "ana", 1),
        row("home", "bia", 2),
        row("admin", "caio", 3));

    private static final KqlTable GUESSED = new KqlTable(List.of(
        new Column("Code", KqlType.LONG, false, true), new Column("Ratio", KqlType.REAL, false, true),
        new Column("When", KqlType.STRING, false, true)), List.of(
        named("Code", 200L, "Ratio", 2.5, "When", "2026-03-04T11:30:00Z"),
        named("Code", 404L, "Ratio", 1.0, "When", "2026-03-01T00:00:00Z")), true);

    private static final KqlTable EMPTY = table(false, "Name:string, Size:long, Seconds:real");

    @Test
    void summarizeNamesAndTypesItsColumnsAsKustoDoes() {
        TypedKql.Result result = run("""
            Requests | summarize count(), countif(Ok), sum(Status), sum(Seconds), avg(Size), dcount(Status),
              min(Time), max(Seconds), make_list(Size), make_set(Status), any(Name) by Name""");

        assertEquals("Name:string, count_:long, countif_Ok:long, sum_Status:long, sum_Seconds:real, avg_Size:real, "
            + "dcount_Status:long, min_Time:datetime, max_Seconds:real, list_Size:dynamic, set_Status:dynamic, "
            + "any_Name:string", schema(result));
        assertEquals(List.of(
            row("home", 2L, 2L, 400L, 0.5, 20.0, 1L, "2026-03-04T10:05:00Z", 0.5, List.of(10L, 30L), List.of(200L),
                "home"),
            row("cart", 2L, 0L, 500L, 3.5, 7.0, 1L, "2026-03-03T09:00:00Z", 2.25, List.of(7L), List.of(500L),
                "cart")),
            result.rows());
    }

    @Test
    void summarizeByBinGroupsTimesAndNumbers() {
        assertEquals(List.of(row("2026-03-03T09:00:00Z", 1L), row("2026-03-04T10:00:00Z", 2L),
            row("2026-03-04T11:00:00Z", 1L)),
            run("Requests | summarize count() by bin(Time, 1h) | order by Time asc").rows());
        assertEquals("Time:datetime, count_:long", schema(run("Requests | summarize count() by bin(Time, 1h)")));
        assertEquals(List.of(row(null, 1L), row(0L, 1L), row(10L, 1L), row(30L, 1L)),
            run("Requests | summarize n = count() by bin(Size, 10) | sort by Size asc").rows());
    }

    @Test
    void aggregatesStandInsideExpressions() {
        TypedKql.Result result = run("""
            Requests
            | summarize Rate = round(100.0 * countif(Status >= 500) / count(), 1), max(Size) - min(Size) by Name
            | order by Name asc""");

        assertEquals("Name:string, Rate:real, Column1:long", schema(result));
        assertEquals(List.of(row("cart", 50.0, 0L), row("home", 0.0, 20L)), result.rows());
    }

    @Test
    void summarizeOverNoRowsGivesOneRowOnlyWithoutGroups() {
        TypedKql.Result whole = run("""
            Nothing
            | summarize count(), sum(Size), avg(Seconds), max(Size), max(Name), make_list(Size), dcount(Name)""");

        assertEquals(List.of(row(0L, 0L, Double.NaN, null, "", List.of(), 0L)), whole.rows());
        TypedKql.Result grouped = run("Nothing | summarize count() by Name");
        assertEquals(List.of(), grouped.rows());
        assertEquals("Name:string, count_:long", schema(grouped));
    }

    @Test
    void argMaxReturnsColumnsOfTheRowWithTheMaximum() {
        TypedKql.Result star = run(
            "Requests | project Time, Name, Status | summarize arg_max(Time, *) by Name | order by Name asc");
        assertEquals("Name:string, Time:datetime, Status:int", schema(star));
        assertEquals(List.of(row("cart", "2026-03-04T10:40:00Z", 500L), row("home", "2026-03-04T11:10:00Z", 200L)),
            star.rows());

        TypedKql.Result some = run("Requests | summarize Last = arg_min(Seconds, Name, Size + 1)");
        assertEquals("Last:real, Name:string, min_Seconds_arg2:long", schema(some));
        assertEquals(List.of(row(0.5, "home", 11L)), some.rows());

        assertEquals("Name:string, Status:int", schema(run("Requests | summarize take_any(Name, Status)")));
        assertEquals("N:string, Last:datetime, Status:int", schema(run(
            "Requests | project Time, Name, Status | summarize Last = arg_max(Time, *) by N = Name")));
        assertEquals("Time:datetime, Time1:datetime, Name:string", schema(run(
            "Requests | project Time, Name | summarize take_any(*) by bin(Time, 1h)")));
    }

    @Test
    void timespansAddUpAndAverage() {
        assertEquals(List.of(row("03:00:00", "01:30:00")), run("""
            Requests | where Name == 'home' | extend Wait = iff(Size == 10, 1h, 2h)
            | summarize sum(Wait), avg(Wait)""").rows());
    }

    @Test
    void extendReadsTheInputAndReplacesAColumnOfTheSameName() {
        TypedKql.Result result = run("Owners | extend Name = toupper(Name), Key = strcat(Name, '-', Status) | take 1");

        assertEquals("Owner:string, Status:int, Name:string, Key:string", schema(result));
        assertEquals(List.of(row("ana", 1L, "HOME", "home-1")), result.rows());
        assertSemantic("Owners | extend A = 1, B = A + 1", "named 'A'");
    }

    @Test
    void projectNamesUnnamedExpressions() {
        assertEquals("Name:string, Size:string, Column1:long, strlen_Name:long, Props_region:dynamic, Name1:string",
            schema(run(
                "Requests | project Name, tostring(Size), Size * 2, strlen(Name), Props.region, tostring(Name)")));
        assertSemantic("Requests | project A = 1, A = 2", "already declared");
    }

    @Test
    void orderByDefaultsToDescendingWithNullsLast() {
        assertEquals(column(2.25, 1.25, 0.5, null), columnOf("Requests | order by Seconds | project Seconds"));
        assertEquals(column(null, 0.5, 1.25, 2.25), columnOf("Requests | sort by Seconds asc | project Seconds"));
        assertEquals(column(0.5, 1.25, 2.25, null),
            columnOf("Requests | sort by Seconds asc nulls last | project Seconds"));
        assertEquals(column(2.25, 1.25), columnOf("Requests | top 2 by Seconds | project Seconds"));
    }

    @Test
    void notANumberSortsNextToNull() {
        String numbers =
            "Requests | extend N = case(Name == 'cart' and isnull(Status), real(nan), Seconds) | project N ";
        assertEquals(column(2.25, 0.5, Double.NaN, null), columnOf(numbers + "| order by N desc"));
        assertEquals(column(null, Double.NaN, 0.5, 2.25), columnOf(numbers + "| order by N asc"));
        assertEquals(column(null, Double.NaN, 2.25, 0.5), columnOf(numbers + "| order by N desc nulls first"));
    }

    @Test
    void distinctAndCountAndProjectAway() {
        assertEquals(List.of(row("home", 200L), row("cart", 500L), row("cart", null)),
            run("Requests | distinct Name, Status").rows());
        assertEquals("Count:long", schema(run("Requests | count")));
        assertEquals(List.of(row(3L)), run("Requests | where isnotnull(Seconds) | count").rows());
        assertEquals("Owner:string", schema(run("Owners | project-away Name, Status")));
    }

    @Test
    void joinIsInnerUniqueByDefaultAndRenamesTheColumnsOfTheRightSide() {
        String left = "Requests | project Name, Status | order by Status desc | join kind=";
        TypedKql.Result unique = run("Requests | project Name, Status | join Owners on Name");
        assertEquals("Name:string, Status:int, Name1:string, Owner:string, Status1:int", schema(unique));
        assertEquals(List.of(row("home", 200L, "home", "ana", 1L), row("home", 200L, "home", "bia", 2L)),
            unique.rows());

        assertEquals(4, run(left + "inner (Owners) on Name").rows().size());
        assertEquals(6, run(left + "leftouter (Owners) on $left.Name == $right.Name").rows().size());
        assertEquals(List.of(row("", null, "admin", "caio", 3L)),
            run(left + "rightouter (Owners) on Name | where Name == ''").rows());
        assertEquals(7, run(left + "fullouter Owners on Name").rows().size());
        assertEquals(List.of(row("home", 200L), row("home", 200L)), run(left + "leftsemi Owners on Name").rows());
        assertEquals(List.of(row("cart", 500L), row("cart", null)), run(left + "leftanti Owners on Name").rows());
        assertEquals("Name:string, Owner:string, Status:int", schema(run(left + "rightanti Owners on Name")));
        assertEquals(List.of(row("admin", "caio", 3L)), run(left + "rightanti Owners on Name").rows());
        assertSemantic("Requests | join Owners on $left.Status == $right.Owner", "of types int and string");
    }

    @Test
    void joinKeysCompareTheTwoZerosAsEqual() {
        String zeros = "Owners | take 1 | project K = -0.0 | join kind=%s (Owners | take 1 | project K = 0.0) on K";
        assertEquals(1, run(zeros.formatted("inner")).rows().size());
        assertEquals(0, run(zeros.formatted("leftanti")).rows().size());
    }

    @Test
    void joinKeepsAColumnNamedLikeItsWorkingKeys() {
        KqlTable odd = table(false, "Name:string, $left0:string, $right0:string", row("home", "a", "b"));
        TypedKql.Result result = TypedKql.run("Odd | join kind=inner (Odd) on Name", Map.of("Odd", odd)::get, NOW);

        assertEquals("Name:string, $left0:string, $right0:string, Name1:string, $left01:string, $right01:string",
            schema(result));
        assertEquals(List.of(row("home", "a", "b", "home", "a", "b")), result.rows());
    }

    @Test
    void unionKeepsEveryColumnAndSplitsOneOfTwoTypes() {
        TypedKql.Result result = run("union (Owners | project Name, Value = Status), "
            + "(Nothing | project Name, Value = Seconds), (Requests | project Ok, Name | take 1)");

        assertEquals("Name:string, Value_int:int, Value_real:real, Ok:bool", schema(result));
        assertEquals(row("home", 1L, null, null), result.rows().getFirst());
        assertEquals(row("home", null, null, true), result.rows().getLast());
        assertEquals("Name:string", schema(run("Owners | union kind=inner (Requests | project Name, Size)")));
    }

    @Test
    void unionReadsASplitColumnFromItsSourceAndKeepsGeneratedNamesUnique() {
        TypedKql.Result result = run("union (Owners | project Value = Status, Value_int = Name | take 1), "
            + "(Requests | project Value = Seconds | take 1)");

        assertEquals("Value_int1:int, Value_real:real, Value_int:string", schema(result));
        assertEquals(List.of(row(1L, null, "home"), row(null, 0.5, "")), result.rows());
    }

    @Test
    void takeAnyOfOneColumnPrefersAValue() {
        assertEquals(List.of(row("2026-03-04T11:10:00Z", 7L)), run("Requests | where Name == 'cart' or Size == 30 "
            + "| order by Size asc nulls first | summarize max(Time), take_any(Size)").rows());
        assertEquals(List.of(row((Object) null)),
            run("Requests | where isnull(Size) | summarize any(Size)").rows());
    }

    @Test
    void joinKeysOfSeveralColumnsCompareColumnByColumn() {
        assertEquals(List.of(), run("Owners | take 1 | project A = strcat('x', '\\0'), B = 'y' "
            + "| join (Owners | take 1 | project A = 'x', B = strcat('\\0', 'y')) on A, B").rows());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
        1 / 2                                              | long     | 0
        real(1) / 2                                        | real     | 0.5
        7 % -5                                             | long     | 2
        -7 % 5                                             | long     | 3
        toint(1) + toint(2)                                | long     | 3
        1 / 0                                              | long     | null
        1h / 1m                                            | real     | 60.0
        2 * 90m                                            | timespan | 03:00:00
        datetime(2026-03-04) - datetime(2026-03-02)        | timespan | 2.00:00:00
        bin(4.5, 1)                                        | real     | 4.0
        bin(-7, 5)                                         | long     | -10
        bin(datetime(1970-05-11 13:45:07), 1d)             | datetime | 1970-05-11T00:00:00Z
        bin(time(16d), 7d)                                 | timespan | 14.00:00:00
        round(2.15, 1)                                     | real     | 2.2
        round(-2.5)                                        | real     | -3.0
        ceiling(1.1)                                       | real     | 2.0
        abs(toint(-5))                                     | long     | 5
        coalesce(tolong('not a number'), tolong('42'), 33) | long     | 42
        coalesce('', 'x')                                  | string   | x
        max_of(10, 1, -3, 17)                              | long     | 17
        min_of(int(null), 3)                               | long     | 3
        todouble('1d')                                     | real     | null
        iff(true, 1, 2.5)                                  | real     | 1.0
        case(false, 'a', 'b')                              | string   | b
        tostring(2.0)                                      | string   | 2
        tostring(1h)                                       | string   | 01:00:00
        tostring(datetime(2026-03-04))                     | string   | 2026-03-04T00:00:00.0000000Z
        tostring(dynamic({'a':1}))                         | string   | {"a":1}
        todatetime('2026-03-04 10:00')                     | datetime | 2026-03-04T10:00:00Z
        totimespan('1.02:03:04.5')                         | timespan | 1.02:03:04.5000000
        toint('x')                                         | int      | null
        tolong(real(nan))                                  | long     | null
        tobool('1')                                        | bool     | true
        parse_json('{"a":{"b":[7]}}').a.b[0]               | dynamic  | 7
        parse_json('')                                     | dynamic  | null
        array_length(split('a__b', '_'))                   | long     | 3
        substring('123456', -2, 2)                         | string   | 56
        indexof('abcdefg', 'cde', 3)                       | long     | -1
        indexof('abcdefg', 'abc', 4294967296)              | long     | -1
        array_length(split('a_b', '_', 4294967296))        | long     | 0
        extract('x=([0-9.]+)', 1, 'hello x=45.6 wo')       | string   | 45.6
        extract('z', 0, 'abc')                             | string   |
        extract('(a)', -1, 'abc')                          | string   |
        extract('(a)', 4294967297, 'abc')                  | string   |
        totimespan('99999999d')                            | timespan | null
        totimespan('99999999999999999999.00:00:00')        | timespan | null
        todatetime('+123456-01-01T00:00:00Z')              | datetime | null
        replace_regex('Number is 1', 'is (\\\\d+)', 'was: \\\\1') | string | Number was: 1
        trim('-+', '--ab--')                               | string   | ab
        strcmp('a', 'b')                                   | long     | -1
        strcat_delim('-', 1, 'A', true)                    | string   | 1-A-true
        now() - ago(1d)                                    | timespan | 1.00:00:00
        startofweek(datetime(2026-03-04 10:00))            | datetime | 2026-03-01T00:00:00Z
        startofmonth(datetime(2026-03-04), -1)             | datetime | 2026-02-01T00:00:00Z
        endofday(datetime(2026-03-04 10:00))               | datetime | 2026-03-04T23:59:59.9999999Z
        dayofweek(datetime(1947-11-30 10:00:05))           | timespan | 00:00:00
        hourofday(datetime(2015-12-14 18:54))              | int      | 18
        datetime_add('month', 1, datetime(2017-01-31))     | datetime | 2017-02-28T00:00:00Z
        datetime_diff('week', datetime(2017-10-29 00:00), datetime(2017-09-30 23:59))  | long | 5
        datetime_diff('hour', datetime(2017-10-31 01:00), datetime(2017-10-30 23:59))  | long | 2
        datetime_diff('year', datetime(2017-01-01), datetime(2000-12-31))              | long | 17
        datetime_diff('nanosecond', datetime(2017-10-30 23:00), datetime(2017-10-30 23:00:00.0000007)) | long | -700
        format_datetime(datetime(2017-01-29 09:00:05), 'yy-MM-dd [HH:mm:ss]')          | string | 17-01-29 [09:00:05]
        format_datetime(datetime(2017-12-14 14:03:04.12345), 'y-M-d h:m:s.fffffff tt')|string|17-12-14 2:3:4.1234500 PM
        'North America' has 'america'                      | bool     | true
        'a_bc' has 'bc'                                    | bool     | true
        'North-America now' has 'america now'              | bool     | true
        'North America' has 'amer'                         | bool     | false
        'North America' hasprefix 'amer'                   | bool     | true
        'North America' hasprefix_cs 'ame'                 | bool     | false
        'North America' hasprefix_cs 'Ame'                 | bool     | true
        'North America' hassuffix_cs 'ica'                 | bool     | true
        'North America' !hassuffix_cs 'icA'                | bool     | true
        'abc' !contains_cs 'B'                             | bool     | true
        'AbC' =~ 'aBc'                                     | bool     | true
        'b' in~ ('A', 'B')                                 | bool     | true
        3 !in (1, 2)                                       | bool     | true
        3 in (dynamic([1, [2, 3]]))                        | bool     | true
        3 !in (dynamic([1, [2, 3]]))                       | bool     | false
        4 in (dynamic([1, [2, 3]]))                        | bool     | false
        int(null) == 5                                     | bool     | false
        int(null) != 5                                     | bool     | true
        int(null) == int(null)                             | bool     | null
        int(null) > 5                                      | bool     | null
        int(null) > 5 or true                              | bool     | true
        int(null) > 5 and true                             | bool     | null
        isempty(strcat(int(null)))                         | bool     | true
        """)
    void scalarExpressionsHaveTheTypeAndTheValueKustoDocuments(String expression, String type, String expected) {
        TypedKql.Result result = run("Requests | take 1 | project X = " + expression);

        assertEquals("X:" + type, schema(result));
        Object value = result.rows().getFirst().getFirst();
        assertEquals(expected == null ? "" : expected, value == null ? "null" : String.valueOf(value));
    }

    @Test
    void whereDropsARowItsPredicateIsNullFor() {
        assertEquals(column(500L), columnOf("Requests | where Status > 200 | project Status"));
        assertEquals(column(500L), columnOf("Requests | where not(Status <= 200) | project Status"));
        assertEquals(column(500L, null), columnOf("Requests | where Status != 200 | project Status"));
        assertEquals(2, run("Requests | where Time between (datetime(2026-03-04 10:00) .. 1h)").rows().size());
        assertEquals(2, run("Requests | where Time !between (datetime(2026-03-04 10:00) .. 1h)").rows().size());
    }

    @Test
    void aDynamicPropertyComparesWithAScalarOfItsKind() {
        assertEquals(2, run("Requests | where Props.region == 'eu'").rows().size());
        assertEquals(1, run("Requests | where Props.tries > 1").rows().size());
        assertEquals(0, run("Requests | where Props.tries == '2'").rows().size());
        assertEquals(1, run("Requests | where Props has 'us'").rows().size());
        assertSemantic("Requests | summarize count() by Props.region", "explicit cast");
        assertSemantic("Requests | project Props.tries + 1", "explicit cast");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Requests | where", "Requests | where Name = 'x'", "Requests | take x", "Requests | take 1.5", "Requests |",
        "Requests | evaluate pivot(Name)", "Requests | mv-expand Props", "Requests | parse Name with *", "print 1",
        "let x = 1; Requests | take x", "union withsource=T Requests, Owners", "Requests | where Name == null",
        "Requests | where Time > datetime(yesterday)", "Requests | where Name has_any ('a')", "Requests | summarize",
        "Requests | order by Name nulls middle", "Requests | project-rename N = Name"})
    void whatDoesNotParseIsASyntaxError(String query) {
        assertFalse(assertThrows(KqlException.class, () -> run(query)).isSemantic());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Requests | where Missing == 1", "Requests | project name", "Requests | where Name",
        "Requests | where Name > 'a'", "Requests | where Name == 5", "Requests | where Time > '2026-03-04'",
        "Requests | extend A = Name + 'x'",
        "Requests | extend A = unixtime_seconds_todatetime(1)", "Requests | where count() > 1",
        "Requests | project strlen(5)", "Requests | summarize percentile(Size, 95)",
        "Requests | summarize Size by Name", "Requests | summarize sum(Name)",
        "Requests | summarize count() by Props", "Requests | order by Props", "Requests | project bin(Time, 5)",
        "Requests | project iff(Ok, 'a', 1)", "Requests | project-away Missing", "Requests | distinct Missing",
        "Requests | join kind=sideways Owners on Name", "Requests | join Owners on Time",
        "Requests | project datetime_diff('century', Time, Time)", "Requests | where Name matches regex '('",
        "Nothing | where Name matches regex '('", "Nothing | project extract('(', 1, Name)",
        "Nothing | project replace_regex(Name, '[', '')", "Nothing | project trim('(', Name)",
        "Requests | project replace_regex(Name, 'o', '\\\\3')"})
    void whatParsesButDoesNotFitTheSchemaIsASemanticError(String query) {
        assertTrue(assertThrows(KqlException.class, () -> run(query)).isSemantic());
    }

    @Test
    void aQueryThatNestsTooDeepIsASyntaxErrorInsteadOfAStackOverflow() {
        for (List<String> nested : List.of(List.of("(", ")"), List.of("-", ""), List.of("Props[", "]"))) {
            String query = "Requests | where " + nested.getFirst().repeat(20_000) + "1" + nested.getLast().repeat(20_000);
            assertFalse(assertThrows(KqlException.class, () -> run(query)).isSemantic());
        }
        assertEquals(4, run("Requests | where " + "(".repeat(150) + "true" + ")".repeat(150)).rows().size());
    }

    @Test
    void aLongChainOfOperatorsIsTooComplexInsteadOfAStackOverflow() {
        for (String link : List.of(" or Status == 1", " and Ok", "['a']")) {
            assertSemantic("Requests | where Props" + link.repeat(20_000), "too complex");
            assertSemantic("Requests | project Props" + link.repeat(20_000), "too complex");
        }
        assertSemantic("Nothing | project 1" + " + 1".repeat(20_000), "too complex");
        assertEquals(1, run("Requests | where Status == 500" + " or Status == 1".repeat(400)).rows().size());
    }

    @Test
    void membershipOfANullIsNullOnlyAmongNulls() {
        for (String nulls : List.of("long(null), 5", "dynamic([null, 5])", "dynamic(null)")) {
            assertEquals(List.of(row((Object) null)),
                run("Requests | where Name == 'cart' and isnull(Size) | project A = Size !in (" + nulls + ")").rows());
            assertEquals(3, run("Requests | where Size !in (" + nulls + ")").rows().size());
        }
        assertEquals(4, run("Requests | where Size !in (5)").rows().size());
        assertEquals(1, run("Requests | where Size in (long(null), 7)").rows().size());
    }

    @Test
    void packingKeepsTheValuesNextToANull() {
        assertEquals(List.of(row(Arrays.asList("cart", null), named("name", "cart", "size", null))),
            run("Requests | where isnull(Size) | project pack_array(Name, Size), bag_pack('name', Name, 'size', Size)")
                .rows());
    }

    @Test
    void aDynamicLiteralStaysDynamicWhateverItHolds() {
        assertEquals("A:dynamic, B:dynamic, C:dynamic, D:long",
            schema(run("Nothing | project A = dynamic(4), B = dynamic(true), C = dynamic('x'), D = tolong(dynamic(4))")));
        assertSemantic("Nothing | project dynamic(4) + 1", "explicit cast");
        assertEquals(1, run("Requests | where Status == dynamic(500)").rows().size());
    }

    @Test
    void aQueryIsRefusedWhetherOrNotTheTableHasRows() {
        assertSemantic("Nothing | where Missing == 1", "Failed to resolve");
        assertSemantic("Nothing | where Name > 'a'", "strcmp()");
    }

    @Test
    void anUnknownNameInAGuessedSchemaIsAColumnWithoutValues() {
        TypedKql.Result result = run("Guessed | project Code, Region | order by Region asc");
        assertEquals("Code:long, Region:string", schema(result));
        assertEquals(List.of(row(200L, ""), row(404L, "")), result.rows());

        for (String predicate : List.of("Region == 'eu'", "Region > 5", "Region > ago(1d)", "Region + 1 == 2", "Region",
                "tolower(Region) has 'x'", "Region.zone == 'a'", "Region in ('a', 'b')", "hourofday(Region) == 3")) {
            assertEquals(List.of(), run("Guessed | where " + predicate).rows(), predicate);
        }
        assertEquals(List.of(row("", 2L, 0L, null)), run("""
            Guessed | summarize count(), dcount(Region), max(Level) by Zone
            | project tostring(Zone), count_, dcount_Region, tolong(max_Level)""").rows());
        assertEquals(2, run("Guessed | where isempty(Region) and isnull(Level)").rows().size());
        assertEquals("Zone:string, Count:long", schema(run("Guessed | summarize Count = count() by Zone")));
        assertSemantic("Guessed | project Code | where Region == 'eu'", "named 'Region'");
        assertSemantic("Guessed | where code == 200", "Did you mean 'Code'");
    }

    @Test
    void aGuessedTypeGivesWayToTheOneTheQueryUses() {
        assertEquals(1, run("Guessed | where Code == '404'").rows().size());
        assertEquals(1, run("Guessed | where Ratio > 2").rows().size());
        assertEquals(1, run("Guessed | where When > ago(1h)").rows().size());
        assertEquals(1, run("Guessed | where When == datetime(2026-03-01)").rows().size());
        assertEquals(List.of(row("00:30:00")), run("Guessed | where Code == 200 | project now() - When").rows());
        assertEquals(column("2026-03-04T11:00:00Z", "2026-03-01T00:00:00Z"),
            columnOf("Guessed | summarize by bin(When, 1h)"));
        assertEquals(1, run("Guessed | where Code startswith '40'").rows().size());
    }

    private static TypedKql.Result run(String query) {
        Map<String, KqlTable> tables =
            Map.of("Requests", REQUESTS, "Owners", OWNERS, "Guessed", GUESSED, "Nothing", EMPTY);
        return TypedKql.run(query, tables::get, NOW);
    }

    private static void assertSemantic(String query, String part) {
        KqlException e = assertThrows(KqlException.class, () -> run(query));
        assertTrue(e.isSemantic() && e.getMessage().contains(part), e.getMessage());
    }

    private static String schema(TypedKql.Result result) {
        return String.join(", ", result.columns().stream().map(c -> c.name() + ":" + c.type().label()).toList());
    }

    private static List<Object> columnOf(String query) {
        List<Object> values = new ArrayList<>();
        run(query).rows().forEach(row -> values.add(row.getFirst()));
        return values;
    }

    private static List<Object> column(Object... values) {
        return Arrays.asList(values);
    }

    private static List<Object> row(Object... values) {
        return Arrays.asList(values);
    }

    private static Map<String, Object> named(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }
        return row;
    }

    @SafeVarargs
    private static KqlTable table(boolean open, String schema, List<Object>... rows) {
        List<Column> columns = Arrays.stream(schema.split(",")).map(c -> c.trim().split(":"))
            .map(c -> new Column(c[0], KqlType.named(c[1]))).toList();
        List<Map<String, Object>> data = new ArrayList<>();
        for (List<Object> row : rows) {
            Map<String, Object> values = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                values.put(columns.get(i).name(), TypedValues.convert(row.get(i), columns.get(i).type()));
            }
            data.add(values);
        }
        return new KqlTable(columns, data, open);
    }
}
