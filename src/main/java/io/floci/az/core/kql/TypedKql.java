package io.floci.az.core.kql;

import io.floci.az.core.kql.Kql.Call;
import io.floci.az.core.kql.Kql.Col;
import io.floci.az.core.kql.Kql.Compiled;
import io.floci.az.core.kql.Kql.Count;
import io.floci.az.core.kql.Kql.Dialect;
import io.floci.az.core.kql.Kql.Distinct;
import io.floci.az.core.kql.Kql.Expr;
import io.floci.az.core.kql.Kql.Extend;
import io.floci.az.core.kql.Kql.Index;
import io.floci.az.core.kql.Kql.Join;
import io.floci.az.core.kql.Kql.JoinKey;
import io.floci.az.core.kql.Kql.Lit;
import io.floci.az.core.kql.Kql.Member;
import io.floci.az.core.kql.Kql.Named;
import io.floci.az.core.kql.Kql.Op;
import io.floci.az.core.kql.Kql.OrderBy;
import io.floci.az.core.kql.Kql.Project;
import io.floci.az.core.kql.Kql.ProjectAway;
import io.floci.az.core.kql.Kql.Query;
import io.floci.az.core.kql.Kql.SortKey;
import io.floci.az.core.kql.Kql.Source;
import io.floci.az.core.kql.Kql.SubquerySource;
import io.floci.az.core.kql.Kql.Summarize;
import io.floci.az.core.kql.Kql.TableSource;
import io.floci.az.core.kql.Kql.Take;
import io.floci.az.core.kql.Kql.Union;
import io.floci.az.core.kql.Kql.Where;
import io.floci.az.core.kql.KqlTable.Column;
import io.floci.az.core.kql.TypedExpressions.Scope;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static io.floci.az.core.kql.KqlType.BOOL;
import static io.floci.az.core.kql.KqlType.DATETIME;
import static io.floci.az.core.kql.KqlType.DYNAMIC;
import static io.floci.az.core.kql.KqlType.INT;
import static io.floci.az.core.kql.KqlType.LONG;
import static io.floci.az.core.kql.KqlType.REAL;
import static io.floci.az.core.kql.KqlType.STRING;
import static io.floci.az.core.kql.KqlType.TIMESPAN;
import static io.floci.az.core.kql.KqlType.UNKNOWN;

/**
 * Runs a Log Analytics query on {@link KqlEngine}. Log Analytics answers the name and the type of every column, also
 * for a result without rows, and refuses a query whose types do not fit before it runs. So the query is typed first:
 * each operator becomes operators of the engine over {@link Compiled} expressions, with the columns it leaves behind.
 */
public final class TypedKql {

    /** Where a query reads its tables from. A table is read once per query, however often the query names it. */
    public interface Tables {
        KqlTable table(String name);
    }

    /** The result table; the values are as the query API writes them. */
    public record Result(List<Column> columns, List<List<Object>> rows) {
    }

    /** The engine's operators a part of the query became, and the columns of their rows. */
    private record Typed(Source source, List<Op> ops, List<Column> columns, boolean open) {

        Typed then(List<Column> newColumns, boolean nowOpen, Op... more) {
            List<Op> all = new ArrayList<>(ops);
            all.addAll(List.of(more));
            return new Typed(source, all, newColumns, nowOpen);
        }

        Query query() {
            return new Query(source, List.copyOf(ops));
        }

        Scope scope() {
            return new Scope(columns, open);
        }

        List<Column> visible() {
            return columns.stream().filter(column -> !column.hidden()).toList();
        }
    }

    private final Tables tables;
    private final TypedExpressions expressions;
    private final Map<String, KqlTable> read = new HashMap<>();
    /** Numbers the columns Kusto names {@code Column1}, {@code Column2}, across the whole query. */
    private int unnamed;

    private TypedKql(Tables tables, Instant now) {
        this.tables = tables;
        this.expressions = new TypedExpressions(now);
    }

    /** @param now what {@code now()} answers */
    public static Result run(String query, Tables tables, Instant now) {
        Query parsed = Kql.parse(query, Dialect.LOG_ANALYTICS);
        try {
            return new TypedKql(tables, now).run(parsed);
        } catch (DateTimeException | ArithmeticException e) {
            throw KqlException.semantic("A value is out of range: " + e.getMessage());
        }
    }

    private Result run(Query query) {
        Typed typed = type(query);
        List<Map<String, Object>> rows = KqlEngine.run(typed.query(), new KqlEngine.Tables() {
            @Override
            public List<Map<String, Object>> rows(String table) {
                return read.get(table).rows();
            }

            @Override
            public List<String> columns(String table) {
                return read.get(table).columns().stream().map(Column::name).toList();
            }
        });
        List<Column> visible = typed.visible();
        List<List<Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            List<Object> values = new ArrayList<>(visible.size());
            for (Column column : visible) {
                Object value = row.get(column.name());
                boolean text = column.type() == STRING || column.type() == UNKNOWN;
                values.add(value == null && text ? "" : KqlText.json(value));
            }
            out.add(values);
        }
        return new Result(visible, out);
    }

    private Typed type(Query query) {
        Typed typed = switch (query.source()) {
            case TableSource source -> {
                KqlTable table = read.computeIfAbsent(source.name(), tables::table);
                yield new Typed(source, List.of(), table.columns(), table.open());
            }
            case SubquerySource sub -> {
                Typed inner = type(sub.query());
                yield new Typed(new SubquerySource(inner.query()), List.of(), inner.columns(), inner.open());
            }
        };
        for (Op op : query.ops()) {
            typed = type(op, typed);
        }
        return typed;
    }

    private Typed type(Op op, Typed input) {
        return switch (op) {
            case Where where -> input.then(input.columns(), input.open(),
                new Where(expressions.predicate(where.predicate(), input.scope(), "'where'")));
            case Take take -> input.then(input.columns(), input.open(), take);
            case Count count -> input.then(List.of(new Column("Count", LONG)), false, count);
            case Extend extend -> extend(extend, input);
            case Project project -> project(calculated(project.columns(), input), List.of(), input, false);
            case ProjectAway away -> projectAway(away, input);
            case OrderBy orderBy -> input.then(input.columns(), input.open(), orderBy(orderBy, input));
            case Distinct distinct -> distinct(distinct, input);
            case Summarize summarize -> summarize(summarize, input);
            case Union union -> union(union, input);
            case Join join -> join(join, input);
        };
    }

    /** A column of an operator's output and the expression behind it. */
    private record Output(Column column, Compiled value) {

        static Output of(Column column) {
            return new Output(column, TypedExpressions.column(column));
        }

        static Output of(String name, Compiled value) {
            return new Output(new Column(name, value.type(), false, value.inferred()), value);
        }
    }

    private static Typed project(List<Output> outputs, List<Named> extra, Typed input, boolean open) {
        List<Named> named = new ArrayList<>();
        outputs.forEach(output -> named.add(new Named(output.column().name(), output.value())));
        named.addAll(extra);
        return input.then(outputs.stream().map(Output::column).toList(), open, new Project(named));
    }

    /** The named expressions of {@code project} and {@code extend}, over the columns the operator reads. */
    private List<Output> calculated(List<Named> columns, Typed input) {
        Names names = new Names(columns);
        List<Output> outputs = new ArrayList<>();
        for (Named column : columns) {
            Compiled value = expressions.bind(column.expr(), input.scope());
            outputs.add(Output.of(names.of(column, input.columns()), value));
        }
        return outputs;
    }

    /** An extended column replaces the one of its name and, like a new one, comes after the others. */
    private Typed extend(Extend extend, Typed input) {
        List<Output> added = calculated(extend.columns(), input);
        Set<String> replaced = new HashSet<>();
        added.forEach(output -> replaced.add(output.column().name()));
        List<Output> outputs = new ArrayList<>();
        for (Column column : input.columns()) {
            if (!replaced.contains(column.name())) {
                outputs.add(Output.of(column));
            }
        }
        outputs.addAll(added);
        return project(outputs, List.of(), input, input.open());
    }

    private Typed projectAway(ProjectAway away, Typed input) {
        Set<Column> dropped = new HashSet<>();
        away.columns().forEach(name -> dropped.add(input.scope().find(name)));
        List<Output> kept = input.columns().stream().filter(column -> !dropped.contains(column))
            .map(Output::of).toList();
        return project(kept, List.of(), input, input.open());
    }

    private OrderBy orderBy(OrderBy orderBy, Typed input) {
        List<SortKey> keys = new ArrayList<>();
        for (SortKey key : orderBy.keys()) {
            Compiled value = expressions.bind(key.expr(), input.scope());
            refuseDynamic(value, "order by");
            boolean nullsFirst = key.nullsFirst() != null ? key.nullsFirst() : !key.descending();
            if (value.type() == REAL) {
                keys.add(new SortKey(TypedExpressions.value(LONG, row -> missingRank(value.value().apply(row))),
                    !nullsFirst, null));
            }
            keys.add(new SortKey(value, key.descending(), nullsFirst));
        }
        return new OrderBy(keys);
    }

    /** NaN sorts between null and the numbers, on the side {@code nulls first} or {@code nulls last} puts null. */
    private static long missingRank(Object value) {
        return value == null ? 0 : value instanceof Double real && real.isNaN() ? 1 : 2;
    }

    private Typed distinct(Distinct distinct, Typed input) {
        List<Output> outputs = new ArrayList<>();
        if (distinct.columns().isEmpty()) {
            input.visible().forEach(column -> outputs.add(Output.of(column)));
        } else {
            List<Named> columns = distinct.columns().stream()
                .map(name -> new Named(null, new Col(List.of(name)))).toList();
            outputs.addAll(calculated(columns, input));
        }
        outputs.forEach(output -> refuseDynamic(output.value(), "distinct"));
        Typed projected = project(outputs, List.of(), input, false);
        return projected.then(projected.columns(), false, new Distinct(List.of()));
    }

    private static void refuseDynamic(Compiled value, String operator) {
        if (value.type() == DYNAMIC) {
            throw KqlException.semantic("'" + operator
                + "' does not take a value of type dynamic. Use an explicit cast such as tostring()");
        }
    }

    /**
     * The groups and the aggregates of the engine fill working columns, and a projection over those gives the output,
     * so that an aggregate may stand inside an expression, as in {@code round(avg(x), 2)}.
     */
    private Typed summarize(Summarize summarize, Typed input) {
        if (summarize.aggregates().isEmpty() && summarize.by().isEmpty()) {
            throw KqlException.parse("summarize needs an aggregate or a 'by' clause");
        }
        List<Named> named = new ArrayList<>(summarize.by());
        named.addAll(summarize.aggregates());
        Names names = new Names(named);
        List<Output> outputs = new ArrayList<>();
        List<Named> groups = new ArrayList<>();
        Set<String> groupColumns = new HashSet<>();
        for (Named by : summarize.by()) {
            if (by.expr() instanceof Col col && col.path().size() == 1) {
                groupColumns.add(col.leaf());
            }
            Compiled value = expressions.bind(by.expr(), input.scope());
            refuseDynamic(value, "summarize by");
            String working = "$by" + groups.size();
            groups.add(new Named(working, value));
            outputs.add(new Output(new Column(names.of(by, input.columns()), value.type(), false, value.inferred()),
                new Compiled(value.type(), value.inferred(), row -> row.get(working))));
        }
        List<Named> aggregates = new ArrayList<>();
        Scope results = new Scope(List.of(), false, call -> aggregate(call, input, aggregates));
        for (Named aggregate : summarize.aggregates()) {
            if (aggregate.expr() instanceof Call call && selectsRow(call)) {
                outputs.addAll(selected(aggregate.name(), call, input, groupColumns, names, aggregates));
            } else {
                Compiled value = expressions.bind(aggregate.expr(), results);
                outputs.add(Output.of(names.of(aggregate, input.columns()), value));
            }
        }
        Typed grouped = input.then(List.of(), false, new Summarize(aggregates, groups));
        return project(outputs, List.of(), grouped, false);
    }

    /** Adds an aggregate to the working columns and answers the expression that reads it. */
    private Compiled aggregate(Call call, Typed input, List<Named> aggregates) {
        String name = call.name();
        if (selectsRow(call) && call.args().size() != 1) {
            throw KqlException.semantic(name + "() yields several columns and cannot stand inside an expression");
        }
        int most = switch (name) {
            case "count" -> 0;
            case "dcount", "make_list", "make_set" -> 2;
            default -> 1;
        };
        if (call.args().size() > most || call.args().size() < Math.min(most, 1)) {
            throw KqlException.semantic(name + "() does not take " + call.args().size() + " arguments");
        }
        if (name.equals("count")) {
            return working(new Call(name, List.of()), LONG, Function.identity(), aggregates);
        }
        Compiled arg = expressions.bind(call.args().getFirst(), input.scope());
        List<Expr> args = new ArrayList<>();
        args.add(arg);
        if (call.args().size() == 2) {
            if (!(call.args().get(1) instanceof Lit lit) || !(lit.value() instanceof Long)) {
                throw KqlException.semantic("The second argument of " + name + "() must be a whole number");
            }
            args.add(lit);
        }
        return switch (name) {
            case "countif" -> working(new Call(name, List.of(TypedExpressions.as(arg, BOOL, "countif()"))), LONG,
                Function.identity(), aggregates);
            case "dcount" -> working(new Call(name, args), LONG, Function.identity(), aggregates);
            case "sum", "avg" -> total(name, arg, aggregates);
            case "make_list", "make_set" -> {
                if (name.equals("make_set")) {
                    refuseDynamic(arg, name + "()");
                }
                yield working(new Call(name, args), DYNAMIC, Function.identity(), aggregates);
            }
            default -> {
                boolean any = name.equals("any") || name.equals("take_any");
                if (!any) {
                    refuseDynamic(arg, name + "()");
                }
                yield working(any ? anyFilled(arg) : new Call(name, args), arg.type(), Function.identity(), aggregates);
            }
        };
    }

    /** {@code sum()} and {@code avg()}; the engine adds numbers, so datetimes and timespans go through their ticks. */
    private static Compiled total(String name, Compiled arg, List<Named> aggregates) {
        boolean sum = name.equals("sum");
        if (arg.type() == TIMESPAN || (arg.type() == DATETIME && !sum)) {
            Compiled ticks = TypedExpressions.cast(arg, LONG);
            return working(new Call(name, List.of(ticks)), arg.type(), value -> {
                if (value == null) {
                    return null;
                }
                long total = Math.round(((Number) value).doubleValue());
                long exact = value instanceof Long whole ? whole : total;
                return arg.type() == TIMESPAN ? KqlText.span(exact) : KqlText.instant(exact);
            }, aggregates);
        }
        Compiled number = arg.type().numeric() ? arg : TypedExpressions.as(arg, REAL, name + "()");
        if (!sum) {
            return working(new Call(name, List.of(number)), REAL, value -> value == null ? Double.NaN : value,
                aggregates);
        }
        KqlType type = number.type() == INT ? LONG : number.type();
        return working(new Call(name, List.of(number)), type, value -> KqlText.convert(value, type), aggregates);
    }

    private static Compiled working(Call call, KqlType type, Function<Object, Object> result, List<Named> aggregates) {
        String column = "$aggregate" + aggregates.size();
        aggregates.add(new Named(column, call));
        return TypedExpressions.value(type, row -> {
            Object value = result.apply(row.get(column));
            return value == null && type == STRING ? "" : value;
        });
    }

    /** {@code arg_max()}, {@code arg_min()} and {@code take_any()}, which answer columns of one row of the group. */
    private static boolean selectsRow(Call call) {
        return switch (call.name()) {
            case "arg_max", "arg_min", "take_any" -> true;
            case "any" -> call.args().size() > 1 || (!call.args().isEmpty() && isStar(call.args().getFirst()));
            default -> false;
        };
    }

    /** {@code take_any()} of a single value: "a non-null/non-empty value, if such value is present". */
    private static Call anyFilled(Compiled value) {
        Compiled filled = TypedExpressions.value(LONG, row -> KqlValues.isEmpty(value.value().apply(row)) ? 0L : 1L);
        return new Call("arg_max", List.of(filled, value));
    }

    private static boolean isStar(Expr expr) {
        return expr instanceof Col col && col.path().equals(List.of("*"));
    }

    /**
     * One output per expression, or per column for {@code *}, which leaves out the columns the query groups by or has
     * selected already. They keep the name of what they read; a given {@code name} goes to the first. All read the same
     * row of the group, because the engine chooses it by the first argument alone.
     */
    private List<Output> selected(String name, Call call, Typed input, Set<String> groupColumns, Names names,
                                  List<Named> aggregates) {
        boolean extreme = call.name().startsWith("arg_");
        List<Expr> args = call.args();
        if (args.isEmpty() || (extreme && isStar(args.getFirst()))) {
            throw KqlException.semantic(call.name() + "() needs an expression");
        }
        Compiled by = extreme ? expressions.bind(args.getFirst(), input.scope()) : null;
        if (by != null) {
            refuseDynamic(by, call.name() + "()");
        }
        String prefix = "any_";
        if (extreme) {
            String primary = derivedName(args.getFirst());
            prefix = call.name().substring("arg_".length()) + "_" + (primary == null ? "" : primary + "_");
        }
        List<Output> outputs = new ArrayList<>();
        Set<String> present = new HashSet<>(groupColumns);
        for (int i = 0; i < args.size(); i++) {
            List<Named> reads = new ArrayList<>();
            if (isStar(args.get(i))) {
                for (Column column : input.visible()) {
                    if (!present.contains(column.name())) {
                        reads.add(new Named(null, new Col(List.of(column.name()))));
                    }
                }
            } else {
                reads.add(new Named(outputs.isEmpty() ? name : null, args.get(i)));
            }
            boolean alone = by == null && args.size() == 1 && !isStar(args.getFirst());
            for (Named read : reads) {
                Compiled value = expressions.bind(read.expr(), input.scope());
                String output = names.orElse(read, input.columns(), (i == 0 && extreme ? prefix : prefix + "arg" + i));
                Call chosen = alone ? anyFilled(value)
                    : new Call(call.name(), by == null ? List.of(value) : List.of(by, value));
                outputs.add(Output.of(output, working(chosen, value.type(), Function.identity(), aggregates)));
                if (read.expr() instanceof Col col && col.path().size() == 1) {
                    present.add(col.leaf());
                }
            }
        }
        return outputs;
    }

    /** A column of a union: what it reads from each input, limited to {@code only} when its name has several types. */
    private record Merged(Column column, String source, KqlType only) {

        boolean reads(Column own) {
            return own.name().equals(source) && (only == null || own.type() == only);
        }
    }

    /**
     * Columns of one name and type are one column; those of one name and several types are one per type, named
     * {@code name_type}. {@code kind=inner} keeps the columns every input has.
     */
    private Typed union(Union union, Typed input) {
        List<Typed> legs = new ArrayList<>();
        legs.add(input);
        union.queries().forEach(query -> legs.add(type(query)));
        Map<String, Set<KqlType>> types = new HashMap<>();
        List<String> order = new ArrayList<>();
        for (Typed leg : legs) {
            for (Column column : leg.columns()) {
                if (!types.containsKey(column.name())) {
                    order.add(column.name());
                }
                types.computeIfAbsent(column.name(), key -> new HashSet<>()).add(column.type());
            }
        }
        List<Merged> merged = new ArrayList<>();
        Set<String> taken = new HashSet<>(order);
        for (String name : order) {
            List<Column> same = legs.stream().flatMap(leg -> leg.columns().stream())
                .filter(column -> column.name().equals(name)).toList();
            long known = types.get(name).stream().filter(type -> type != UNKNOWN).count();
            if (union.inner() && (same.size() < legs.size() || known > 1)) {
                continue;
            }
            boolean hidden = same.stream().allMatch(Column::hidden);
            boolean inferred = same.stream().anyMatch(Column::inferred);
            KqlType common = TypedExpressions.common(same.stream().map(TypedExpressions::column).toList());
            if (known < 2 || (inferred && common != null)) {
                merged.add(new Merged(new Column(name, common, hidden, inferred), name, null));
                continue;
            }
            for (KqlType type : types.get(name).stream().filter(type -> type != UNKNOWN).sorted().toList()) {
                String split = name + "_" + type.label();
                String unique = split;
                for (int suffix = 1; !taken.add(unique); suffix++) {
                    unique = split + suffix;
                }
                merged.add(new Merged(new Column(unique, type, hidden, false), name, type));
            }
        }
        List<Column> columns = merged.stream().map(Merged::column).toList();
        List<Query> others = new ArrayList<>();
        for (Typed leg : legs.subList(1, legs.size())) {
            others.add(aligned(leg, merged).query());
        }
        return aligned(input, merged).then(columns, legs.stream().anyMatch(Typed::open) && !union.inner(),
            new Union(others, false));
    }

    private static Typed aligned(Typed leg, List<Merged> merged) {
        List<Output> outputs = new ArrayList<>();
        for (Merged target : merged) {
            Compiled value = leg.columns().stream().filter(target::reads).findFirst().map(TypedExpressions::column)
                .orElseGet(() -> TypedExpressions.value(UNKNOWN, row -> null));
            outputs.add(new Output(target.column(), TypedExpressions.cast(value, target.column().type())));
        }
        return project(outputs, List.of(), leg, false);
    }

    /**
     * The right side takes its output names first, so that the engine joins two disjoint sets of columns, and the keys
     * of both sides go through working columns of one type. A kind named after the right side is the left one with the
     * sides exchanged.
     */
    private Typed join(Join join, Typed left) {
        Typed right = type(join.right());
        boolean exchanged = join.kind().startsWith("right");
        String kind = switch (join.kind()) {
            case "inner", "innerunique", "leftouter", "fullouter", "leftsemi", "leftanti", "leftantisemi", "anti" ->
                join.kind();
            case "rightouter", "rightsemi", "rightanti", "rightantisemi" -> join.kind().replaceFirst("right", "left");
            default -> throw KqlException.semantic("Unknown join kind '" + join.kind() + "'");
        };
        List<Output> leftColumns = left.columns().stream().map(Output::of).toList();
        List<Output> rightColumns = new ArrayList<>();
        Set<String> reserved = new HashSet<>();
        left.columns().forEach(column -> reserved.add(column.name()));
        Set<String> taken = new HashSet<>(reserved);
        right.columns().forEach(column -> reserved.add(column.name()));
        for (Column column : right.columns()) {
            String name = column.name();
            for (int suffix = 1; !taken.add(name); suffix++) {
                name = column.name() + suffix;
                while (reserved.contains(name)) {
                    name = column.name() + ++suffix;
                }
            }
            rightColumns.add(new Output(column.as(name), TypedExpressions.column(column)));
        }
        reserved.addAll(taken);
        List<Named> leftKeys = new ArrayList<>();
        List<Named> rightKeys = new ArrayList<>();
        List<JoinKey> keys = new ArrayList<>();
        for (JoinKey key : join.keys()) {
            Compiled l = keyColumn(key.left(), left);
            Compiled r = keyColumn(key.right(), right);
            KqlType type = TypedExpressions.common(List.of(l, r));
            if (type == null) {
                throw KqlException.semantic("The join keys '" + key.left().getFirst() + "' and '"
                    + key.right().getFirst() + "' are of types " + l.type().label() + " and " + r.type().label());
            }
            String leftKey = workingKey("$left" + keys.size(), reserved);
            String rightKey = workingKey("$right" + keys.size(), reserved);
            leftKeys.add(new Named(leftKey, keyValue(l, type)));
            rightKeys.add(new Named(rightKey, keyValue(r, type)));
            keys.add(exchanged ? new JoinKey(List.of(rightKey), List.of(leftKey))
                : new JoinKey(List.of(leftKey), List.of(rightKey)));
        }
        boolean oneSide = kind.startsWith("leftsemi") || kind.startsWith("leftanti") || kind.equals("anti");
        List<Output> ownRight = oneSide ? right.columns().stream().map(Output::of).toList() : rightColumns;
        Typed first = project(leftColumns, leftKeys, left, left.open());
        Typed second = project(ownRight, rightKeys, right, right.open());
        Typed from = exchanged ? second : first;
        Typed to = exchanged ? first : second;
        List<Column> columns = new ArrayList<>();
        if (!oneSide || !exchanged) {
            columns.addAll(first.columns());
        }
        if (!oneSide || exchanged) {
            columns.addAll(second.columns());
        }
        List<Output> outputs = new ArrayList<>();
        for (Column column : columns) {
            outputs.add(new Output(column, TypedExpressions.cast(TypedExpressions.column(column), column.type())));
        }
        Typed joined = from.then(columns, oneSide ? from.open() : left.open() || right.open(),
            new Join(kind, to.query(), keys));
        return project(outputs, List.of(), joined, joined.open());
    }

    private static String workingKey(String name, Set<String> columns) {
        String key = name;
        while (!columns.add(key)) {
            key = "$" + key;
        }
        return key;
    }

    /** The engine matches keys by their text, in which the two zeros of a {@code real} differ. */
    private static Compiled keyValue(Compiled key, KqlType type) {
        Compiled cast = TypedExpressions.cast(key, type);
        return type != REAL ? cast
            : TypedExpressions.value(REAL, row -> cast.value().apply(row) instanceof Double real ? real + 0.0 : null);
    }

    private Compiled keyColumn(List<String> path, Typed side) {
        if (path.size() > 1) {
            throw KqlException.semantic("A join key must be a column, not '" + String.join(".", path) + "'");
        }
        Compiled key = expressions.bind(new Col(path), side.scope());
        refuseDynamic(key, "join on");
        return key;
    }

    /** The names an operator gives its columns: the given ones, or those Kusto derives, made unique by a number. */
    private final class Names {

        private final Set<String> given = new HashSet<>();
        private final Set<String> used = new HashSet<>();

        Names(List<Named> columns) {
            for (Named column : columns) {
                if (column.name() != null && !given.add(column.name())) {
                    throw KqlException.semantic("A column named '" + column.name() + "' is already declared");
                }
            }
        }

        String of(Named column, List<Column> input) {
            return orElse(column, input, null);
        }

        /** As {@link #of}, with the name {@code fallback} for an expression Kusto derives none from. */
        String orElse(Named column, List<Column> input, String fallback) {
            if (column.name() != null) {
                used.add(column.name());
                return column.name();
            }
            String derived = derivedName(column.expr());
            if (derived == null && fallback == null) {
                do {
                    derived = "Column" + ++unnamed;
                } while (holds(input, derived) || given.contains(derived) || used.contains(derived));
                used.add(derived);
                return derived;
            }
            String base = derived == null ? fallback : derived;
            String name = base;
            for (int suffix = 1; given.contains(name) || !used.add(name); suffix++) {
                name = base + suffix;
            }
            return name;
        }

        private static boolean holds(List<Column> columns, String name) {
            return columns.stream().anyMatch(column -> column.name().equals(name));
        }
    }

    /** The name Kusto gives an expression without one, or null. */
    private static String derivedName(Expr expr) {
        return switch (expr) {
            case Col col -> String.join("_", col.path());
            case Member member -> suffixed(member.target(), member.name());
            case Index index -> index.index() instanceof Lit lit
                ? suffixed(index.target(), String.valueOf(lit.value())) : null;
            case Call call -> derivedName(call);
            default -> null;
        };
    }

    private static String suffixed(Expr target, String suffix) {
        String name = derivedName(target);
        return name == null ? null : name + "_" + suffix;
    }

    private static String derivedName(Call call) {
        String first = call.args().isEmpty() ? null : derivedName(call.args().getFirst());
        String suffix = first == null ? "" : first;
        return switch (call.name()) {
            case "tostring", "toint", "tolong", "todouble", "toreal", "tobool", "toboolean", "todatetime", "totimespan",
                 "todynamic", "parse_json", "bin", "floor", "startofday", "format_datetime", "abs", "round", "ceiling",
                 "split" -> first;
            case "count", "countif", "dcount", "sum", "avg", "min", "max", "any", "strlen" ->
                call.name() + "_" + suffix;
            case "make_list", "make_set" -> call.name().substring("make_".length()) + "_" + suffix;
            default -> null;
        };
    }
}
