"""OpenUI Lang (https://www.openui.com/docs/openui-lang/specification): parser and evaluator.

A program is one statement per line, `name = Expression` or `$state = default`; the entry is the
statement named `root`. Lenient where models tend to stray: statements may span lines inside
brackets, named arguments and comments are accepted, and a statement that does not parse is skipped
with an error instead of failing the whole program. The same language as the Android app's.
"""
import math
import re
from dataclasses import dataclass, field
from decimal import ROUND_HALF_UP, Context, Decimal
from typing import Any

# The parameters of each component, in order. The prompt in OpenUi.java lists the same.
PARAMS = {name: params.split() for name, params in {
    "Stack": "children direction gap align", "Card": "children variant", "CardHeader": "title subtitle",
    "TextContent": "text variant", "Callout": "text variant title", "Divider": "",
    "Stat": "label value change trend", "Progress": "value label max", "Tags": "items", "List": "items ordered",
    "Table": "columns", "Col": "label values align", "CodeBlock": "code language",
    "BarChart": "labels series variant", "LineChart": "labels series", "PieChart": "labels values variant",
    "Series": "name values", "Tabs": "items", "TabItem": "label children", "Accordion": "items",
    "AccordionItem": "title children open", "Button": "label action variant", "Buttons": "buttons",
    "Form": "id buttons controls", "FormControl": "label field hint", "Input": "name placeholder type rules value",
    "TextArea": "name placeholder rules value", "Select": "name items placeholder rules value",
    "SelectItem": "value label", "Checkbox": "name label value", "Slider": "name min max step value",
}.items()}
_ACTIONS = {"ToAssistant", "OpenUrl", "Set", "Reset", "Run"}


# -------------------------------------------------------------------- syntax tree

@dataclass(slots=True)
class Lit:
    value: Any


@dataclass(slots=True)
class Arr:
    items: list


@dataclass(slots=True)
class Obj:
    fields: dict


@dataclass(slots=True)
class Ref:
    name: str


@dataclass(slots=True)
class StateRef:
    name: str  # Without the $.


@dataclass(slots=True)
class Call:
    """Name(args), a component, or @Name(args), a function or action."""
    name: str
    builtin: bool
    args: list
    named: dict


@dataclass(slots=True)
class Member:
    target: Any
    name: str


@dataclass(slots=True)
class Index:
    target: Any
    index: Any


@dataclass(slots=True)
class Unary:
    op: str
    operand: Any


@dataclass(slots=True)
class Binary:
    op: str
    left: Any
    right: Any


@dataclass(slots=True)
class Ternary:
    cond: Any
    then: Any
    otherwise: Any


@dataclass
class Program:
    statements: dict = field(default_factory=dict)  # The last definition of a name wins.
    state: dict = field(default_factory=dict)  # $name = default, by name without the $.
    errors: list = field(default_factory=list)

    def entry(self):
        if "root" in self.statements:
            return "root"
        return next((name for name, node in self.statements.items() if isinstance(node, Call) and not node.builtin), None)


# -------------------------------------------------------------------- tokens

IDENT, STATE, AT, STRING, NUMBER, PUNCT, NEWLINE, EOF = range(8)
_STATEMENT = re.compile(r"\s*\$?[A-Za-z_][A-Za-z0-9_]*\s*=(?!=)")
_NUMBER = re.compile(r"[\d._]+(?:[eE][+-]?\d+)?")
_WORD = re.compile(r"[$@]?(\w+)")
_ESCAPES = {"n": "\n", "t": "\t", "r": ""}


def tokenize(src):
    """(type, text) pairs. Line breaks end statements only outside brackets, except that a line that
    starts a new statement always does, so one unbalanced bracket cannot swallow the rest."""
    out = []
    depth = i = 0
    n = len(src)
    line_start = True
    while i < n:
        c = src[i]
        if line_start:
            line_start = False
            if depth and _STATEMENT.match(src[i:src.find("\n", i) if "\n" in src[i:] else n]):
                depth = 0
                out.append((NEWLINE, "\n"))
        if c == "\n":
            if not depth:
                out.append((NEWLINE, "\n"))
            line_start = True
            i += 1
        elif c.isspace():
            i += 1
        elif src.startswith("//", i) or c == "#" and (not out or out[-1][0] == NEWLINE):
            end = src.find("\n", i)
            i = n if end < 0 else end
        elif c in "\"'“":
            text, i = _string(src, i + 1, "”" if c == "“" else c)
            out.append((STRING, text))
        elif c.isdigit() or c == "." and src[i + 1:i + 2].isdigit():
            match = _NUMBER.match(src, i)
            out.append((NUMBER, match[0].replace("_", "")))
            i = match.end()
        elif match := _WORD.match(src, i):
            out.append(({"$": STATE, "@": AT}.get(c, IDENT), match[1]))
            i = match.end()
        else:
            op = src[i:i + 2] if src[i:i + 2] in ("==", "!=", "<=", ">=", "&&", "||") else c
            if op in "([{":
                depth += 1
            elif op in ")]}":
                depth = max(0, depth - 1)
            out.append((PUNCT, op))
            i += len(op)
    out.append((EOF, ""))
    return out


def _string(src, i, close):
    """The text up to the closing quote or the end of the line, and where it ends."""
    out = []
    while i < len(src) and src[i] not in (close, "\n"):
        c = src[i]
        if c == "\\" and i + 1 < len(src):
            i += 1
            c = src[i]
            if c == "u" and re.match(r"[0-9a-fA-F]{4}", src[i + 1:i + 5]):
                out.append(chr(int(src[i + 1:i + 5], 16)))
                i += 4
            else:
                out.append(_ESCAPES.get(c, c))
        else:
            out.append(c)
        i += 1
    text = "".join(out)
    if any("\ud800" <= c <= "\udfff" for c in text):  # Emoji written as two halves.
        text = text.encode("utf-16", "surrogatepass").decode("utf-16", "replace")
    return text, i + 1 if i < len(src) and src[i] == close else i


# -------------------------------------------------------------------- parser

class ParseError(Exception):
    pass


_LEVELS = (("||",), ("&&",), ("==", "!="), ("<", ">", "<=", ">="), ("+", "-"), ("*", "/", "%"))


class _Parser:
    def __init__(self, tokens):
        self.tokens = tokens
        self.at = 0

    def peek(self, ahead=0):
        return self.tokens[min(self.at + ahead, len(self.tokens) - 1)]

    def is_(self, punct, ahead=0):
        return self.peek(ahead) == (PUNCT, punct)

    def next(self):
        token = self.peek()
        if token[0] not in (EOF, NEWLINE):  # The end of a statement is not consumed.
            self.at += 1
        return token

    def expect(self, punct):
        token = self.next()
        if token != (PUNCT, punct):
            raise ParseError(f"expected '{punct}', found {_show(token)}")

    def statements(self, program):
        line = 1
        while self.peek()[0] != EOF:
            if self.peek()[0] == NEWLINE:
                self.at += 1
                line += 1
                continue
            try:
                kind, name = self.next()
                if kind not in (IDENT, STATE):
                    raise ParseError(f"expected a statement name, found {_show((kind, name))}")
                if self.next() != (PUNCT, "="):
                    raise ParseError(f"expected '=' after {name}")
                value = self.expression()
                if self.peek()[0] not in (NEWLINE, EOF):
                    raise ParseError(f"unexpected {_show(self.peek())} after the value of {name}")
                (program.state if kind == STATE else program.statements)[name] = value
            except (ParseError, RecursionError) as e:
                program.errors.append(f"line {line}: {e}")
                while self.peek()[0] not in (NEWLINE, EOF):
                    self.at += 1

    def expression(self):
        cond = self.binary(0)
        if not self.is_("?"):
            return cond
        self.at += 1
        then = self.expression()
        self.expect(":")
        return Ternary(cond, then, self.expression())

    def binary(self, level):
        if level == len(_LEVELS):
            return self.unary()
        left = self.binary(level + 1)
        while self.peek()[0] == PUNCT and self.peek()[1] in _LEVELS[level]:
            op = self.next()[1]
            left = Binary(op, left, self.binary(level + 1))
        return left

    def unary(self):
        if self.is_("!") or self.is_("-"):
            return Unary(self.next()[1], self.unary())
        node = self.primary()
        while True:
            if self.is_("."):
                self.at += 1
                kind, name = self.next()
                if kind != IDENT:
                    raise ParseError("expected a field name after '.'")
                node = Member(node, name)
            elif self.is_("["):
                self.at += 1
                index = self.expression()
                self.expect("]")
                node = Index(node, index)
            else:
                return node

    def primary(self):
        token = kind, text = self.next()
        if kind == STRING:
            return Lit(text)
        if kind == NUMBER:
            try:
                return Lit(float(text))
            except ValueError:
                return Lit(0.0)
        if kind == STATE:
            return StateRef(text)
        if kind == AT:
            self.expect("(")
            return self.arguments(text, True)
        if kind == IDENT:
            if text in ("true", "false", "null"):
                return Lit({"true": True, "false": False}.get(text))
            if self.is_("("):
                self.at += 1
                return self.arguments(text, False)
            return Ref(text)
        if token == (PUNCT, "("):
            inner = self.expression()
            self.expect(")")
            return inner
        if token == (PUNCT, "["):
            items = []
            while not self.is_("]"):
                items.append(self.expression())
                self.separator("]")
            self.at += 1
            return Arr(items)
        if token == (PUNCT, "{"):
            fields = {}
            while not self.is_("}"):
                key = self.next()
                if key[0] not in (IDENT, STRING):
                    raise ParseError(f"expected a field name, found {_show(key)}")
                self.expect(":")
                fields[key[1]] = self.expression()
                self.separator("}")
            self.at += 1
            return Obj(fields)
        raise ParseError(f"unexpected {_show(token)}")

    def separator(self, close):
        if not self.is_(close):
            self.expect(",")

    def arguments(self, name, builtin):
        args, named = [], {}
        while not self.is_(")"):
            if self.peek()[0] == IDENT and self.is_(":", 1):
                key = self.next()[1]
                self.at += 1
                named[key] = self.expression()
            else:
                args.append(self.expression())
            self.separator(")")
        self.at += 1
        return Call(name, builtin, args, named)


def _show(token):
    return {NEWLINE: "end of line", EOF: "end of program"}.get(token[0], f"'{token[1]}'")


def parse(source, streaming=False):
    """While streaming the last line is not complete yet, so it is left out, and errors are not reported."""
    text = (source or "").replace("\r\n", "\n")
    if streaming:
        text = text[:text.rfind("\n") + 1]
    program = Program()
    _Parser(tokenize(text)).statements(program)
    if streaming:
        program.errors.clear()
    return program


# -------------------------------------------------------------------- evaluation

@dataclass(slots=True)
class UiNode:
    """A component with evaluated arguments. Equal ones look the same."""
    name: str
    args: list
    named: dict
    bound: str | None = None  # The $variable given as its value, for inputs.

    def arg(self, param):
        if param in self.named:
            return self.named[param]
        params = PARAMS.get(self.name, ())
        i = params.index(param) if param in params else -1
        return self.args[i] if 0 <= i < len(self.args) else None

    def string(self, param):
        value = self.arg(param)
        return None if value is None else to_text(value)


@dataclass(slots=True)
class Action:
    """What a button does; the arguments are evaluated when it is pressed."""
    steps: list


class Evaluator:
    """Values are str, float, bool, None, list, dict, UiNode and Action. References to statements that
    do not exist (yet, while streaming) are None, which shows as nothing."""

    def __init__(self, program, state):
        self.program = program
        self.state = state
        self._cache = {}
        self._evaluating = set()
        for name, node in program.state.items():
            if name not in state:
                state[name] = self.eval(node)

    def root(self):
        self._cache.clear()  # State may have changed.
        entry = self.program.entry()
        return None if entry is None else self._ref(entry)

    def now(self, node):
        """The value with the state as it is at this moment."""
        self._cache.clear()
        return self.eval(node)

    def eval(self, node):
        match node:
            case Lit(value):
                return value
            case Ref(name):
                return self._ref(name)
            case StateRef(name):
                return self.state.get(name)
            case Arr(items):
                return [self.eval(item) for item in items]
            case Obj(fields):
                return {key: self.eval(value) for key, value in fields.items()}
            case Call():
                return self._call(node)
            case Member(target, name):
                return _member(self.eval(target), name)
            case Index(target, index):
                target, index = self.eval(target), self.eval(index)
                if isinstance(target, list) and isinstance(index, float):
                    return target[int(index)] if math.isfinite(index) and 0 <= int(index) < len(target) else None
                return None if index is None else _member(target, to_text(index))
            case Unary(op, operand):
                value = self.eval(operand)
                return not truthy(value) if op == "!" else -number(value)
            case Binary():
                return self._binary(node)
            case Ternary(cond, then, otherwise):
                return self.eval(then if truthy(self.eval(cond)) else otherwise)
        return None

    def _ref(self, name):
        if name in self._cache:
            return self._cache[name]
        node = self.program.statements.get(name)
        if node is None or name in self._evaluating:
            return None  # Not defined yet, or a cycle.
        self._evaluating.add(name)
        try:
            value = self._cache[name] = self.eval(node)
            return value
        finally:
            self._evaluating.remove(name)

    def _call(self, call):
        if call.builtin:
            return Action([call]) if call.name in _ACTIONS else self._function(call)
        if call.name == "Action":  # Action([@A(...), @B(...)])
            steps = []
            for arg in call.args:
                for item in arg.items if isinstance(arg, Arr) else [arg]:
                    value = self.eval(item)
                    if isinstance(value, Action):
                        steps += value.steps
            return Action(steps)
        node = UiNode(call.name, [self.eval(a) for a in call.args], {k: self.eval(v) for k, v in call.named.items()})
        params = PARAMS.get(call.name, ())
        if "value" in params:
            i = params.index("value")
            source = call.named.get("value") or (call.args[i] if i < len(call.args) else None)
            node.bound = source.name if isinstance(source, StateRef) else None
        return node

    def _function(self, call):
        args = [self.eval(a) for a in call.args]
        first = args[0] if args else None
        numbers = [number(o) for o in first if o is not None] if isinstance(first, list) else []
        second = args[1] if len(args) > 1 else None
        match call.name:
            case "Count":
                return float(len(first)) if isinstance(first, (list, str)) else 0.0
            case "Sum":
                return float(sum(numbers))
            case "Avg":
                return sum(numbers) / len(numbers) if numbers else 0.0
            case "Min":
                return min(numbers, default=None)
            case "Max":
                return max(numbers, default=None)
            case "Round":
                value = number(first)
                scale = 10.0 ** max(0, min(10, int(number(second))))
                return math.floor(value * scale + 0.5) / scale if math.isfinite(value * scale) else value
            case "Join":
                separator = ", " if second is None else to_text(second)
                return separator.join(map(to_text, first)) if isinstance(first, list) else ""
        return None

    def _binary(self, node):
        op = node.op
        left = self.eval(node.left)
        if op == "&&":
            return self.eval(node.right) if truthy(left) else left
        if op == "||":
            return left if truthy(left) else self.eval(node.right)
        right = self.eval(node.right)
        if op == "+" and (isinstance(left, str) or isinstance(right, str)):
            return to_text(left) + to_text(right)
        if op in ("==", "!="):
            return _equal(left, right) == (op == "==")
        if op in ("<", ">", "<=", ">="):
            if not (isinstance(left, str) and isinstance(right, str)):
                left, right = number(left), number(right)
            return {"<": left < right, ">": left > right, "<=": left <= right, ">=": left >= right}[op]
        a, b = number(left), number(right)
        if op in "/%" and b == 0:
            return None
        try:
            return {"+": lambda: a + b, "-": lambda: a - b, "*": lambda: a * b, "/": lambda: a / b,
                    "%": lambda: math.fmod(a, b)}[op]()
        except (ValueError, OverflowError):
            return None


def _member(target, name):
    if isinstance(target, dict):
        return target.get(name)
    if name == "length" and isinstance(target, (list, str)):
        return float(len(target))
    if isinstance(target, list):  # rows.title is every row's title.
        return [_member(item, name) for item in target]
    return target.arg(name) if isinstance(target, UiNode) else None


def _equal(a, b):
    if a is None or b is None:
        return a is b
    if isinstance(a, float) or isinstance(b, float):
        return number(a) == number(b)
    return type(a) is type(b) and a == b


def truthy(value):
    return value is not None if isinstance(value, (dict, UiNode, Action)) else bool(value)


def number(value):
    if isinstance(value, (float, bool)):
        return float(value)
    if isinstance(value, str) and re.fullmatch(r"[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?", text := value.strip().replace(",", "")):
        return float(text)
    return 0.0


def to_text(value):
    """For display: 3.0 is "3", 0.1 + 0.2 is "0.3"."""
    if value is None or isinstance(value, (UiNode, Action)):
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, float):
        if not math.isfinite(value):
            return "NaN" if math.isnan(value) else "∞" if value > 0 else "-∞"
        text = format(Context(prec=12, rounding=ROUND_HALF_UP).create_decimal(Decimal(value)), "f")
        text = text.rstrip("0").rstrip(".") if "." in text else text
        return "0" if text in ("-0", "") else text
    if isinstance(value, list):
        return ", ".join(map(to_text, value))
    if isinstance(value, dict):
        return "{" + ", ".join(f"{k}: {to_text(v)}" for k, v in value.items()) + "}"
    return str(value)


# -------------------------------------------------------------------- programs in messages

@dataclass(slots=True)
class Segment:
    ui: bool
    text: str
    closed: bool = True  # For programs: whether the closing fence has arrived.


def _opens(line):
    return line.startswith("```") and line[3:].strip().lower() in ("openui-lang", "openui", "openuilang")


def has_ui(message):
    return "```" in message and any(_opens(line.strip()) for line in message.split("\n"))


def split(message):
    """The text and the ```openui-lang programs of a message, in order."""
    out = []
    lines = []
    program = other = False  # Inside a program, or inside a fence of another language, which is text.

    def end(ui, closed=True):
        if lines or ui:
            out.append(Segment(ui, "".join(lines), closed))
            lines.clear()

    for line in re.findall(r"[^\n]*\n|[^\n]+", message):
        stripped = line.strip()
        if program:
            if stripped == "```":
                end(True)
                program = False
                continue
        elif other:
            other = stripped != "```"
        elif _opens(stripped):
            end(False)
            program = True
            continue
        else:
            other = stripped.startswith("```")
        lines.append(line)
    end(program, not program)
    return out


def without_ui(message, placeholder=""):
    """The message with a short note in place of each program, for reading aloud."""
    return "".join(placeholder + "\n" if s.ui else s.text for s in split(message)) if has_ui(message) else message
