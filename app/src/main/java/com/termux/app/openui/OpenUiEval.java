package com.termux.app.openui;

import com.termux.app.openui.OpenUiParser.Arr;
import com.termux.app.openui.OpenUiParser.Binary;
import com.termux.app.openui.OpenUiParser.Call;
import com.termux.app.openui.OpenUiParser.Index;
import com.termux.app.openui.OpenUiParser.Lit;
import com.termux.app.openui.OpenUiParser.Member;
import com.termux.app.openui.OpenUiParser.Node;
import com.termux.app.openui.OpenUiParser.Obj;
import com.termux.app.openui.OpenUiParser.Program;
import com.termux.app.openui.OpenUiParser.Ref;
import com.termux.app.openui.OpenUiParser.StateRef;
import com.termux.app.openui.OpenUiParser.Ternary;
import com.termux.app.openui.OpenUiParser.Unary;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates a parsed program into a tree of {@link UiNode}s. Values are Java objects: String,
 * Double, Boolean, null, List, Map, UiNode and Action. References to statements that do not
 * exist (yet, while streaming) evaluate to null, which renders as nothing.
 */
public final class OpenUiEval {

    /** A component call with evaluated arguments. */
    public static final class UiNode {
        public final String name;
        public final List<Object> args;
        public final Map<String, Object> named;
        /** The call it came from (to find a {@code $variable} an input is bound to). */
        public final Call source;

        UiNode(String name, List<Object> args, Map<String, Object> named, Call source) {
            this.name = name;
            this.args = args;
            this.named = named;
            this.source = source;
        }

        /** Name of the {@code $variable} passed for a parameter, or null if it is not one. */
        public String boundState(String param) {
            Node node = source.named.get(param);
            if (node == null) {
                int i = OpenUiLibrary.paramIndex(name, param);
                node = i >= 0 && i < source.args.size() ? source.args.get(i) : null;
            }
            return node instanceof StateRef ? ((StateRef) node).name : null;
        }

        /** The argument for a parameter of the library, by name (named, else positional). */
        public Object arg(String param) {
            if (named.containsKey(param)) {
                return named.get(param);
            }
            int i = OpenUiLibrary.paramIndex(name, param);
            return i >= 0 && i < args.size() ? args.get(i) : null;
        }

        public String string(String param) {
            Object v = arg(param);
            return v == null ? null : OpenUiEval.toText(v);
        }
    }

    /** Actions to run when a button is pressed; arguments are evaluated at that time. */
    public static final class Action {
        public final List<Call> steps;

        Action(List<Call> steps) {
            this.steps = steps;
        }
    }

    private static final Set<String> ACTIONS = new HashSet<>(java.util.Arrays.asList(
            "ToAssistant", "OpenUrl", "Set", "Reset", "Run"));

    private final Program mProgram;
    private final Map<String, Object> mState;
    private final Map<String, Object> mCache = new HashMap<>();
    private final Set<String> mEvaluating = new HashSet<>();

    /** @param state current values of {@code $variables}; missing ones get their declared default. */
    public OpenUiEval(Program program, Map<String, Object> state) {
        mProgram = program;
        mState = state;
        for (Map.Entry<String, Node> e : program.state.entrySet()) {
            if (!mState.containsKey(e.getKey())) {
                mState.put(e.getKey(), eval(e.getValue()));
            }
        }
    }

    public Program program() {
        return mProgram;
    }

    public Map<String, Object> state() {
        return mState;
    }

    /** Evaluates the entry statement; null when there is none. */
    public Object root() {
        String entry = mProgram.entry();
        return entry == null ? null : ref(entry);
    }

    /** Re-evaluates from scratch (after state changed). */
    public void invalidate() {
        mCache.clear();
    }

    public Object eval(Node node) {
        if (node instanceof Lit) {
            return ((Lit) node).value;
        }
        if (node instanceof Ref) {
            return ref(((Ref) node).name);
        }
        if (node instanceof StateRef) {
            return mState.get(((StateRef) node).name);
        }
        if (node instanceof Arr) {
            List<Object> out = new ArrayList<>();
            for (Node item : ((Arr) node).items) {
                out.add(eval(item));
            }
            return out;
        }
        if (node instanceof Obj) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Node> e : ((Obj) node).fields.entrySet()) {
                out.put(e.getKey(), eval(e.getValue()));
            }
            return out;
        }
        if (node instanceof Call) {
            return call((Call) node);
        }
        if (node instanceof Member) {
            return member(eval(((Member) node).target), ((Member) node).name);
        }
        if (node instanceof Index) {
            Object target = eval(((Index) node).target);
            Object index = eval(((Index) node).index);
            if (target instanceof List && index instanceof Double) {
                List<?> list = (List<?>) target;
                int i = ((Double) index).intValue();
                return i >= 0 && i < list.size() ? list.get(i) : null;
            }
            return index == null ? null : member(target, toText(index));
        }
        if (node instanceof Unary) {
            Object v = eval(((Unary) node).operand);
            return ((Unary) node).op.equals("!") ? !truthy(v) : -number(v);
        }
        if (node instanceof Binary) {
            return binary((Binary) node);
        }
        if (node instanceof Ternary) {
            Ternary t = (Ternary) node;
            return truthy(eval(t.cond)) ? eval(t.then) : eval(t.otherwise);
        }
        return null;
    }

    private Object ref(String name) {
        if (mCache.containsKey(name)) {
            return mCache.get(name);
        }
        Node node = mProgram.statements.get(name);
        if (node == null || !mEvaluating.add(name)) {
            return null; // Not defined (yet), or a cycle.
        }
        try {
            Object value = eval(node);
            mCache.put(name, value);
            return value;
        } finally {
            mEvaluating.remove(name);
        }
    }

    private Object call(Call call) {
        if (call.builtin && ACTIONS.contains(call.name) || !call.builtin && call.name.equals("Action")) {
            return action(call);
        }
        if (call.builtin) {
            return function(call);
        }
        List<Object> args = new ArrayList<>();
        for (Node a : call.args) {
            args.add(eval(a));
        }
        Map<String, Object> named = new HashMap<>();
        for (Map.Entry<String, Node> e : call.named.entrySet()) {
            named.put(e.getKey(), eval(e.getValue()));
        }
        return new UiNode(call.name, args, named, call);
    }

    private Action action(Call call) {
        if (call.builtin) {
            return new Action(Collections.singletonList(call));
        }
        // Action([@A(...), @B(...)]): flatten the steps.
        List<Call> steps = new ArrayList<>();
        for (Node a : call.args) {
            List<Node> items = a instanceof Arr ? ((Arr) a).items : Collections.singletonList(a);
            for (Node item : items) {
                Object v = eval(item);
                if (v instanceof Action) {
                    steps.addAll(((Action) v).steps);
                }
            }
        }
        return new Action(steps);
    }

    private Object function(Call call) {
        List<Object> args = new ArrayList<>();
        for (Node a : call.args) {
            args.add(eval(a));
        }
        Object first = args.isEmpty() ? null : args.get(0);
        List<Double> numbers = new ArrayList<>();
        if (first instanceof List) {
            for (Object o : (List<?>) first) {
                if (o != null) {
                    numbers.add(number(o));
                }
            }
        }
        switch (call.name) {
            case "Count":
                return first instanceof List ? (double) ((List<?>) first).size()
                        : first instanceof String ? (double) ((String) first).length() : 0d;
            case "Sum": {
                double sum = 0;
                for (double d : numbers) {
                    sum += d;
                }
                return sum;
            }
            case "Avg": {
                double sum = 0;
                for (double d : numbers) {
                    sum += d;
                }
                return numbers.isEmpty() ? 0d : sum / numbers.size();
            }
            case "Min":
                return numbers.isEmpty() ? null : Collections.min(numbers);
            case "Max":
                return numbers.isEmpty() ? null : Collections.max(numbers);
            case "Round": {
                int digits = args.size() > 1 ? (int) number(args.get(1)) : 0;
                double scale = Math.pow(10, Math.max(0, Math.min(10, digits)));
                return Math.round(number(first) * scale) / scale;
            }
            case "Join": {
                String sep = args.size() > 1 && args.get(1) != null ? toText(args.get(1)) : ", ";
                StringBuilder s = new StringBuilder();
                if (first instanceof List) {
                    for (Object o : (List<?>) first) {
                        s.append(s.length() > 0 ? sep : "").append(toText(o));
                    }
                }
                return s.toString();
            }
            default:
                return null;
        }
    }

    private Object binary(Binary b) {
        String op = b.op;
        if (op.equals("&&")) {
            Object l = eval(b.left);
            return truthy(l) ? eval(b.right) : l;
        }
        if (op.equals("||")) {
            Object l = eval(b.left);
            return truthy(l) ? l : eval(b.right);
        }
        Object l = eval(b.left);
        Object r = eval(b.right);
        switch (op) {
            case "+":
                if (l instanceof String || r instanceof String) {
                    return toText(l) + toText(r);
                }
                return number(l) + number(r);
            case "-":
                return number(l) - number(r);
            case "*":
                return number(l) * number(r);
            case "/":
                return number(r) == 0 ? null : number(l) / number(r);
            case "%":
                return number(r) == 0 ? null : number(l) % number(r);
            case "==":
                return equal(l, r);
            case "!=":
                return !equal(l, r);
            default: {
                int cmp = l instanceof String && r instanceof String ? ((String) l).compareTo((String) r)
                        : Double.compare(number(l), number(r));
                switch (op) {
                    case "<": return cmp < 0;
                    case ">": return cmp > 0;
                    case "<=": return cmp <= 0;
                    default: return cmp >= 0;
                }
            }
        }
    }

    private static Object member(Object target, String name) {
        if (target instanceof Map) {
            return ((Map<?, ?>) target).get(name);
        }
        if (target instanceof List) {
            List<?> list = (List<?>) target;
            if (name.equals("length")) {
                return (double) list.size();
            }
            // Plucks the field from each element: rows.title -> every row's title.
            List<Object> out = new ArrayList<>();
            for (Object o : list) {
                out.add(member(o, name));
            }
            return out;
        }
        if (target instanceof String && name.equals("length")) {
            return (double) ((String) target).length();
        }
        if (target instanceof UiNode) {
            return ((UiNode) target).arg(name);
        }
        return null;
    }

    private static boolean equal(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a instanceof Double || b instanceof Double) {
            return number(a) == number(b);
        }
        return a.equals(b);
    }

    public static boolean truthy(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof Double) {
            return (Double) v != 0;
        }
        if (v instanceof String) {
            return !((String) v).isEmpty();
        }
        if (v instanceof List) {
            return !((List<?>) v).isEmpty();
        }
        return true;
    }

    public static double number(Object v) {
        if (v instanceof Double) {
            return (Double) v;
        }
        if (v instanceof Boolean) {
            return (Boolean) v ? 1 : 0;
        }
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim().replace(",", ""));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    /** Text for display: 3.0 shows as "3", 0.1 + 0.2 as "0.3". */
    public static String toText(Object v) {
        if (v == null) {
            return "";
        }
        if (v instanceof Double) {
            double d = (Double) v;
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return String.valueOf(d);
            }
            BigDecimal bd = new BigDecimal(d).round(new java.math.MathContext(12)).stripTrailingZeros();
            return bd.scale() < 0 ? bd.setScale(0).toPlainString() : bd.toPlainString();
        }
        if (v instanceof List) {
            StringBuilder s = new StringBuilder();
            for (Object o : (List<?>) v) {
                s.append(s.length() > 0 ? ", " : "").append(toText(o));
            }
            return s.toString();
        }
        if (v instanceof UiNode || v instanceof Action) {
            return "";
        }
        return String.valueOf(v);
    }
}
