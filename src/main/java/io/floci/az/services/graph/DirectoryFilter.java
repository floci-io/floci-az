package io.floci.az.services.graph;

import io.floci.az.services.entra.DirectoryObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The supported Graph directory filters: string equality and membership on a property of the entity set, joined with
 * {@code and} and {@code or}. As in OData, {@code and} binds tighter; parentheses are not supported.
 */
final class DirectoryFilter {

    private static final String STRING = "'(?:[^']|'')*'";
    private static final Pattern LITERAL = Pattern.compile(STRING);
    private static final Pattern VALUES = Pattern.compile("\\(\\s*" + STRING + "(?:\\s*,\\s*" + STRING + ")*\\s*\\)");

    /** Groups filter on {@code id} or {@code displayName}. */
    static final DirectoryFilter GROUPS = new DirectoryFilter("group", "id or displayName", "id", "displayName");

    /** Users filter on {@code id}, {@code displayName}, {@code mail}, {@code userPrincipalName} or {@code userType}. */
    static final DirectoryFilter USERS = new DirectoryFilter("user",
            "id, displayName, mail, userPrincipalName or userType",
            "id", "displayName", "mail", "userPrincipalName", GraphUsers.USER_TYPE);

    private final String kind;
    private final Pattern comparison;
    private final String supported;

    private DirectoryFilter(String kind, String supported, String... properties) {
        this.kind = kind;
        this.supported = supported;
        this.comparison = Pattern.compile("\\s*(" + String.join("|", properties) + ")\\s+(eq|in)\\s+(.+?)\\s*");
    }

    Predicate<DirectoryObject> compile(String filter) {
        if (filter == null || filter.isBlank()) {
            return object -> true;
        }
        Predicate<DirectoryObject> any = object -> false;
        for (String alternative : split(filter, "or")) {
            Predicate<DirectoryObject> all = object -> true;
            for (String clause : split(alternative, "and")) {
                all = all.and(comparison(clause));
            }
            any = any.or(all);
        }
        return any;
    }

    /** {@code filter} cut at each {@code operator} that is outside a string literal. */
    private static List<String> split(String filter, String operator) {
        List<String> parts = new ArrayList<>();
        Matcher matched = Pattern.compile(STRING + "|(?<!\\s)\\s+(" + operator + ")\\s+").matcher(filter);
        int start = 0;
        while (matched.find()) {
            if (matched.group(1) != null) {
                parts.add(filter.substring(start, matched.start()));
                start = matched.end();
            }
        }
        parts.add(filter.substring(start));
        return parts;
    }

    private Predicate<DirectoryObject> comparison(String filter) {
        Matcher matched = comparison.matcher(filter);
        if (!matched.matches()) {
            throw new IllegalArgumentException("Supported " + kind + " filters use eq or in on " + supported + ".");
        }
        String property = matched.group(1);
        String operation = matched.group(2);
        String argument = matched.group(3);
        Pattern shape = "eq".equals(operation) ? LITERAL : VALUES;
        if (!shape.matcher(argument).matches()) {
            throw new IllegalArgumentException("Invalid string value in " + kind + " filter.");
        }
        Set<String> values = new HashSet<>();
        Matcher literals = LITERAL.matcher(argument);
        while (literals.find()) {
            String literal = literals.group();
            values.add(literal.substring(1, literal.length() - 1).replace("''", "'").toLowerCase(Locale.ROOT));
        }
        return object -> {
            String value = switch (property) {
                case "id" -> object.id();
                case GraphUsers.USER_TYPE -> GraphUsers.userType(object);
                default -> object.text(property);
            };
            return value != null && values.contains(value.toLowerCase(Locale.ROOT));
        };
    }
}
