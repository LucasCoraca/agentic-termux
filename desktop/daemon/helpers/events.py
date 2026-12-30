"""The user's calendars, through Evolution Data Server: the ones GNOME Calendar shows, online accounts included.
One JSON request on standard input, one JSON answer on standard output. Times are seconds since 1970."""
import configparser
import ctypes
import ctypes.util
import datetime
import json
import re
import sys
import uuid

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

EDS = "org.gnome.evolution.dataserver."
SOURCES = "/org/gnome/evolution/dataserver/SourceManager"


class Problem(Exception):
    pass


class Bus:
    def __init__(self):
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)

    def call(self, name, path, interface, method, args=None):
        return self.bus.call_sync(name, path, interface, method, args, None, Gio.DBusCallFlags.NONE, 60_000, None).unpack()

    def names(self, prefix):
        """Names carry a version that changes between releases."""
        found = []
        for method in ("ListActivatableNames", "ListNames"):
            found += self.call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", method)[0]
        return next((n for n in found if re.fullmatch(re.escape(prefix) + r"\d+", n)), None)


class Calendar:
    def __init__(self, bus, source, data):
        self.bus = bus
        self.source = source
        self.name = data.get("Data Source", "DisplayName", fallback="Calendar")
        self.parent = data.get("Data Source", "Parent", fallback="")
        self.account = {"local-stub": "On this computer"}.get(self.parent, "")
        self._path = None

    def open(self, factory):
        path, name = self.bus.call(factory, "/org/gnome/evolution/dataserver/CalendarFactory", EDS + "CalendarFactory",
                                   "OpenCalendar", GLib.Variant("(s)", (self.source,)))
        self._path, self._name = path, name
        self.call("Open")
        return self

    def call(self, method, args=None):
        return self.bus.call(self._name, self._path, EDS + "Calendar", method, args)

    @property
    def writable(self):
        return self.bus.call(self._name, self._path, "org.freedesktop.DBus.Properties", "Get",
                             GLib.Variant("(ss)", (EDS + "Calendar", "Writable")))[0]


def open_calendars(bus):
    registry, factory = bus.names(EDS + "Sources"), bus.names(EDS + "Calendar")
    if not registry or not factory:
        raise Problem("this computer has no calendar service (Evolution Data Server, which GNOME Calendar uses)")
    objects = bus.call(registry, SOURCES, "org.freedesktop.DBus.ObjectManager", "GetManagedObjects")[0]
    found, names = [], {}
    for interfaces in objects.values():
        source = interfaces.get(EDS + "Source")
        if not source:
            continue
        data = configparser.ConfigParser(interpolation=None, strict=False)
        data.optionxform = str
        data.read_string(source["Data"])
        names[source["UID"]] = data.get("Data Source", "DisplayName", fallback="")
        on = data.getboolean("Data Source", "Enabled", fallback=True)
        # Birthdays come from contacts, weather from the network: GNOME Calendar hides unselected ones too.
        if data.has_section("Calendar") and on and data.getboolean("Calendar", "Selected", fallback=True) \
                and data.get("Calendar", "BackendName", fallback="") not in ("weather",):
            found.append(Calendar(bus, source["UID"], data))
    opened = []
    for calendar in found:
        calendar.account = calendar.account or names.get(calendar.parent, "")
        try:
            opened.append(calendar.open(factory))
        except GLib.Error:
            pass  # An account that cannot be reached must not hide the others.
    # The computer's own first: it is there without an account and always writable.
    return sorted(opened, key=lambda c: (c.source != "system-calendar", c.name.lower()))


# ---- iCalendar, read by the library the calendar service itself uses: it knows every way to repeat.

class Span(ctypes.Structure):
    _fields_ = [("start", ctypes.c_longlong), ("end", ctypes.c_longlong), ("busy", ctypes.c_int)]


class Time(ctypes.Structure):
    _fields_ = [(n, ctypes.c_int) for n in ("year", "month", "day", "hour", "minute", "second", "is_date", "is_daylight")] \
        + [("zone", ctypes.c_void_p)]


EACH = ctypes.CFUNCTYPE(None, ctypes.c_void_p, ctypes.POINTER(Span), ctypes.c_void_p)


def library():
    name = ctypes.util.find_library("ical")
    if not name:
        raise Problem("the calendar library (libical) is missing")
    ical = ctypes.CDLL(name)
    for function in ("icalparser_parse_string", "icalcomponent_get_first_component", "icaltimezone_get_utc_timezone",
                     "icalcomponent_get_inner"):
        getattr(ical, function).restype = ctypes.c_void_p
    ical.icalcomponent_get_inner.argtypes = [ctypes.c_void_p]
    ical.icalcomponent_get_first_component.argtypes = [ctypes.c_void_p, ctypes.c_int]
    ical.icalcomponent_free.argtypes = [ctypes.c_void_p]
    ical.icaltimezone_get_utc_timezone.argtypes = []
    ical.icaltime_from_timet_with_zone.restype = Time
    ical.icaltime_from_timet_with_zone.argtypes = [ctypes.c_longlong, ctypes.c_int, ctypes.c_void_p]
    ical.icaltime_as_timet_with_zone.restype = ctypes.c_longlong
    ical.icaltime_as_timet_with_zone.argtypes = [Time, ctypes.c_void_p]
    ical.icalcomponent_get_recurrenceid.restype = Time
    ical.icalcomponent_get_recurrenceid.argtypes = [ctypes.c_void_p]
    ical.icalcomponent_foreach_recurrence.argtypes = [ctypes.c_void_p, Time, Time, EACH, ctypes.c_void_p]
    ical.icalcomponent_string_to_kind.argtypes = [ctypes.c_char_p]
    return ical


def lines(ical):
    """(name, parameters, value) of an event's own lines; reminders inside it are skipped."""
    inside = 0
    for line in re.sub(r"\r?\n[ \t]", "", ical).splitlines():
        if line.startswith("BEGIN:"):
            inside += line != "BEGIN:VEVENT"
        elif line.startswith("END:"):
            inside -= line != "END:VEVENT"
        elif not inside:
            match = re.match(r'([A-Za-z0-9-]+)((?:;[^:"]*(?:"[^"]*")?)*):(.*)', line)
            if match:
                yield match[1].upper(), match[2], match[3]


def unescape(text):
    return re.sub(r"\\(.)", lambda m: "\n" if m[1] in "nN" else m[1], text)


def escape(text):
    return re.sub(r"([\\;,])", r"\\\1", text).replace("\r", "").replace("\n", "\\n")


def occurrences(ical, calendar, text, start, end):
    """[(start, end)] of an event between two times, and when it replaces one occurrence, which."""
    zones = ""
    for zone in set(re.findall(r'TZID="?([^":;]+)"?:', re.sub(r"\r?\n[ \t]", "", text))):
        try:
            zones += calendar.call("GetTimezone", GLib.Variant("(s)", (zone,)))[0].strip() + "\r\n"
        except GLib.Error:
            pass  # The library knows the usual ones by itself.
    whole = ical.icalparser_parse_string(f"BEGIN:VCALENDAR\r\nVERSION:2.0\r\n{zones}{text.strip()}\r\nEND:VCALENDAR\r\n".encode())
    if not whole:
        return [], None
    event = ical.icalcomponent_get_first_component(whole, ical.icalcomponent_string_to_kind(b"VEVENT"))
    utc = ical.icaltimezone_get_utc_timezone()
    found = []
    each = EACH(lambda _, span, __: found.append((span.contents.start, span.contents.end)))
    # Wider than asked: whole days are UTC midnights here, which are not midnights where the user is.
    ical.icalcomponent_foreach_recurrence(event, ical.icaltime_from_timet_with_zone(start - 172_800, 0, utc),
                                          ical.icaltime_from_timet_with_zone(end + 172_800, 0, utc), each, None)
    instead = None
    if "\nRECURRENCE-ID" in text:
        replaced = ical.icalcomponent_get_recurrenceid(event)
        instead = ical.icaltime_as_timet_with_zone(replaced, replaced.zone or utc)
    ical.icalcomponent_free(whole)
    return found, instead


def floating(values, name):
    """Whether a time is the same on every clock (a whole day, or no time zone): those are read as UTC."""
    parameters, value = values.get(name, ("", ""))
    return "TZID=" not in parameters and not value.endswith("Z")


def here(seconds):
    """The time on the user's clock that a floating time is."""
    return int(datetime.datetime.fromtimestamp(seconds, datetime.timezone.utc).replace(tzinfo=None).timestamp())


def list_events(request):
    ical = library()
    start, end = request["start"], request["end"]
    stamp = [datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
             for t in (start - 86_400, end + 86_400)]
    query = f'(occur-in-time-range? (make-time "{stamp[0]}") (make-time "{stamp[1]}"))'
    events = []
    for calendar in open_calendars(Bus()):
        found, replaced = [], set()
        for text in calendar.call("GetObjectList", GLib.Variant("(s)", (query,)))[0]:
            values = {name: (parameters, value) for name, parameters, value in lines(text)}
            uid = values.get("UID", ("", ""))[1]
            all_day = "VALUE=DATE" in values.get("DTSTART", ("", ""))[0].replace("VALUE=DATE-TIME", "")
            spans, instead = occurrences(ical, calendar, text, start, end)
            if instead is not None:
                instead = here(instead) if floating(values, "RECURRENCE-ID") else instead
                replaced.add((uid, instead))
            for begin, finish in spans:
                if all_day:
                    finish = max(finish, begin + 86_400)
                if floating(values, "DTSTART"):
                    begin, finish = here(begin), here(finish)
                if begin < end and (finish > start or begin >= start):
                    found.append((uid, instead, begin, finish, all_day, values))
        for uid, instead, begin, finish, all_day, values in found:
            if instead is None and (uid, begin) in replaced:
                continue  # Moved or changed: the other one is what happens.
            text = {key: unescape(values.get(name, ("", ""))[1]).strip()
                    for key, name in (("title", "SUMMARY"), ("location", "LOCATION"), ("description", "DESCRIPTION"))}
            events.append({**text, "id": uid, "start": begin, "end": finish, "allDay": all_day, "calendar": calendar.name})
    return {"events": sorted(events, key=lambda e: e["start"])}


def calendars(_):
    return {"calendars": [{"name": c.name, "account": c.account, "writable": c.writable} for c in open_calendars(Bus())]}


def add(request):
    wanted = request.get("calendar", "").strip().lower()
    writable = [c for c in open_calendars(Bus()) if c.writable]
    chosen = next((c for c in writable if not wanted or c.name.lower() == wanted), None)
    if not chosen:
        names = ", ".join(c.name for c in writable)
        raise Problem((f'there is no calendar named "{request["calendar"].strip()}" that can be written to.' if wanted
                       else "there is no calendar that can be written to.") + (f" Available: {names}." if names else ""))

    def moment(seconds, day):
        if day:
            return ";VALUE=DATE:" + datetime.datetime.fromtimestamp(seconds).strftime("%Y%m%d")
        return ":" + datetime.datetime.fromtimestamp(seconds, datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")

    uid = uuid.uuid4().hex
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    event = ["BEGIN:VEVENT", "UID:" + uid, "DTSTAMP:" + now, "SUMMARY:" + escape(request["title"]),
             "DTSTART" + moment(request["start"], request["allDay"]), "DTEND" + moment(request["end"], request["allDay"])]
    for key, name in (("location", "LOCATION"), ("description", "DESCRIPTION")):
        if request.get(key):
            event.append(f"{name}:{escape(request[key])}")
    if request.get("reminder", -1) >= 0:
        event += ["BEGIN:VALARM", "ACTION:DISPLAY", "DESCRIPTION:" + escape(request["title"]),
                  f"TRIGGER;RELATED=START:-PT{request['reminder']}M", "END:VALARM"]
    event.append("END:VEVENT")
    made = chosen.call("CreateObjects", GLib.Variant("(asu)", (["\r\n".join(event) + "\r\n"], 0)))[0]
    return {"id": made[0] if made else uid, "calendar": chosen.name}


def delete(request):
    for calendar in open_calendars(Bus()):
        try:
            text = calendar.call("GetObject", GLib.Variant("(ss)", (request["id"], "")))[0]
        except GLib.Error:
            continue
        title = next((unescape(v) for n, _, v in lines(text) if n == "SUMMARY"), "(no title)")
        calendar.call("RemoveObjects", GLib.Variant("(a(ss)su)", ([(request["id"], "")], "all", 0)))
        return {"title": title}
    raise Problem(f"there is no event with id {request['id']}.")


if __name__ == "__main__":
    asked = json.load(sys.stdin)
    try:
        answer = {"list": list_events, "calendars": calendars, "add": add, "delete": delete}[asked["op"]](asked)
    except Problem as e:
        answer = {"error": str(e)}
    except GLib.Error as e:
        answer = {"error": "the calendar could not be used: " + e.message}
    json.dump(answer, sys.stdout)
