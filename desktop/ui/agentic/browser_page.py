"""The pages of the agent's browser, in WebKit. Started by browser_host.py, which gives it a display."""
import base64
import json
import os
import re
import socket
import threading
from urllib.parse import unquote, urlsplit

import gi

gi.require_version("Gdk", "4.0")
gi.require_version("Gtk", "4.0")
gi.require_version("WebKit", "6.0")
from gi.repository import Gdk, GdkPixbuf, Gio, GLib, Gtk, WebKit  # noqa: E402

PHONE = ("Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) "
         "Version/18.5 Mobile/15E148 Safari/604.1")

# Runs before the page's own scripts: console calls are formatted here, so objects arrive as JSON
# with the caller's file and line, and errors no one catches are reported.
CONSOLE_HOOK = r"""(function(){
if(window.__agentConsole)return;Object.defineProperty(window,'__agentConsole',{value:1});
var bridge;try{bridge=webkit.messageHandlers.agentLog;}catch(x){return;}
function send(level,text){try{bridge.postMessage(JSON.stringify([level,text]));}catch(x){}}
function error(v){var s=v.stack||'';var t=String(v);return s&&s.indexOf(t)<0?t+'\n'+s:s||t;}
function fmt(v){try{if(v instanceof Error)return error(v);
if(typeof v==='object'&&v!==null){if(typeof Node!=='undefined'&&v instanceof Node)
return '<'+(v.nodeName||'node').toLowerCase()+(v.id?'#'+v.id:'')+(v.className&&typeof v.className=='string'?'.'+v.className.trim().split(/\s+/).join('.'):'')+'>';
var seen=new WeakSet();var s=JSON.stringify(v,function(k,x){if(typeof x==='object'&&x!==null){if(seen.has(x))return '[Circular]';seen.add(x);}
if(typeof x==='function')return '[Function '+(x.name||'')+']';if(typeof x==='bigint')return x+'n';if(x===undefined)return '[undefined]';return x;});
if(s===undefined)s=String(v);return s.length>2000?s.slice(0,2000)+'…':s;}
if(typeof v==='function')return '[Function '+(v.name||'')+']';if(typeof v==='symbol'||typeof v==='bigint')return v.toString();
if(v===undefined)return 'undefined';return String(v);}catch(x){return String(v);}}
function place(file,line){file=(file||'').split(/[?#]/)[0].split('/').pop()||(file?'/':'');return file?' ('+file+':'+line+')':'';}
['log','info','warn','error','debug','assert'].forEach(function(m){var o=console[m];if(!o)return;
console[m]=function(){var args=Array.prototype.slice.call(arguments);
if(m=='assert'){if(args.shift())return o.apply(console,arguments);args.unshift('Assertion failed:');}
var loc='';try{var st=(new Error().stack||'').split('\n')[1]||'';
var mm=st.match(/^(?:.*?@)?(.*):(\d+):\d+$/);if(mm)loc=place(mm[1],mm[2]);}catch(x){}
send(m=='assert'?'error':m,args.map(fmt).join(' ')+loc);return o.apply(console,arguments);};});
window.addEventListener('error',function(e){if(e.message)send('error','Uncaught '+e.message+place(e.filename,e.lineno));},true);
window.addEventListener('unhandledrejection',function(e){send('error','Uncaught (in promise) '+fmt(e.reason));});
window.addEventListener('securitypolicyviolation',function(e){
send('error','Refused by the page\'s Content-Security-Policy ('+e.effectiveDirective+'): '+(e.blockedURI||'inline'));});
})();"""

LOCAL = re.compile(r"localhost|127\.0\.0\.1|\[?::1\]?|0\.0\.0\.0|.*\.localhost")


def is_local(host):
    return bool(host and LOCAL.fullmatch(host))


class Page:
    """One browser: a window with one view."""

    def __init__(self, app, name):
        self.app = app
        self.name = name
        self.loading = False
        self.error = None
        self.url = ""
        self.trusted = set()
        self.uploads = None
        self.main_failed = self.showing_error = False
        self.wanted = "about:blank"
        self.early = None  # Lines about a page whose address is not known yet.
        content = WebKit.UserContentManager()
        content.register_script_message_handler("agentLog", None)
        content.connect("script-message-received::agentLog", self._console)
        content.add_script(WebKit.UserScript.new(CONSOLE_HOOK, WebKit.UserContentInjectedFrames.ALL_FRAMES,
                                                 WebKit.UserScriptInjectionTime.START, None, None))
        settings = WebKit.Settings(enable_smooth_scrolling=False, enable_back_forward_navigation_gestures=False,
                                   javascript_can_open_windows_automatically=False, enable_developer_extras=False,
                                   hardware_acceleration_policy=WebKit.HardwareAccelerationPolicy.NEVER)
        self.view = v = WebKit.WebView(network_session=app.session, web_context=app.context, user_content_manager=content,
                                       settings=settings, is_muted=True)
        v.set_background_color(Gdk.RGBA(1, 1, 1, 1))
        for signal, handler in (
                ("load-changed", self._load_changed), ("load-failed", self._load_failed),
                ("load-failed-with-tls-errors", self._tls_failed), ("resource-load-started", self._resource),
                ("decide-policy", self._decide), ("create", self._create), ("script-dialog", self._dialog),
                ("run-file-chooser", self._choose), ("permission-request", self._permission),
                ("web-process-terminated", self._crashed), ("notify::estimated-load-progress", lambda *_: self.changed()),
                ("notify::title", lambda *_: self.changed()), ("notify::uri", self._uri_changed),
                ("enter-fullscreen", lambda *_: True), ("print", lambda *_: True), ("show-notification", lambda *_: True)):
            v.connect(signal, handler)
        self.window = Gtk.Window(title=name, decorated=False, child=v)
        self.window.present()
        v.grab_focus()

    # ---------------------------------------------------------------- reports

    def log(self, line, notable=False, page=False):
        if self.early is not None:
            self.early.append((line, notable))
            return
        self.app.send({"event": "log", "b": self.name, "line": line, "notable": notable, "page": page})

    def state(self):
        v = self.view
        return {"url": self.url, "title": v.get_title() or "", "loading": self.loading, "error": self.error,
                "progress": round(v.get_estimated_load_progress() * 100) if self.loading else 100,
                "back": v.can_go_back(), "forward": v.can_go_forward()}

    def changed(self):
        self.app.send({"event": "state", "b": self.name, **self.state()})

    def _console(self, _, value):
        try:
            level, text = json.loads(value.to_string())
            self.log(f"[{level}] {text}", level == "error")
        except (ValueError, TypeError):
            pass

    def _uri_changed(self, *_):
        self.url = self.view.get_uri() or self.url
        self.changed()

    # ---------------------------------------------------------------- loading

    def _load_changed(self, view, event):
        if event == WebKit.LoadEvent.STARTED:
            self.url = view.get_uri() or ""
            self.loading = True
            if self.main_failed:  # The error page that follows a failure is not a new page.
                self.main_failed, self.showing_error = False, True
            else:
                self.error = None
                self.early = self.early or []
        elif event == WebKit.LoadEvent.COMMITTED:
            self.url = view.get_uri() or self.url
            if self.url == "about:blank" != self.wanted and not self.showing_error:
                self.error, self.url = "the browser does not open this address (is the port a blocked one?)", self.wanted
            self._new_page()
        elif event == WebKit.LoadEvent.FINISHED:
            self.showing_error = False
            self.loading = False
        self.changed()

    def _new_page(self):
        early, self.early = self.early, None
        if early is not None:
            self.log(f"── page: {self.url} ──", page=True)
            for line in early:
                self.log(*line)

    def _load_failed(self, view, event, uri, error):
        # A download took over, a new page was asked for, or the page was refused (reported there).
        if error.matches(WebKit.policy_error_quark(), WebKit.PolicyError.FRAME_LOAD_INTERRUPTED_BY_POLICY_CHANGE) \
                or error.matches(WebKit.network_error_quark(), WebKit.NetworkError.CANCELLED):
            early, self.early = self.early, None
            for line in early or ():
                self.log(*line)
            self.loading = False
            self.changed()
            return True
        self.error = self.error or error.message
        self.url = uri
        self._new_page()
        self.main_failed = True
        self.changed()
        return False

    def _tls_failed(self, view, uri, certificate, errors):
        host = urlsplit(uri).hostname
        if is_local(host) and host not in self.trusted:
            # Servers under development often use certificates of their own.
            self.trusted.add(host)
            self.log(f"[network] accepted the self-signed certificate of {host} (allowed for localhost only)")
            self.app.session.allow_tls_certificate_for_host(certificate, f"[{host}]" if ":" in host else host)
            view.load_uri(uri)
            return True
        flags = Gio.TlsCertificateFlags
        reason = next((text for flag, text in ((flags.BAD_IDENTITY, "certificate for another host"), (flags.EXPIRED, "expired certificate"),
                                               (flags.NOT_ACTIVATED, "certificate not valid yet"), (flags.REVOKED, "revoked certificate"),
                                               (flags.UNKNOWN_CA, "untrusted certificate")) if errors & flag), "invalid certificate")
        self.error = f"certificate error: {reason}"
        self.log(f"[network] certificate error for {uri} ({reason}); not loaded", True)
        return False  # Goes on as any other failure.

    def _resource(self, view, resource, request):
        method = request.get_http_method() or "GET"
        state = {}

        def is_page():
            return resource is view.get_main_resource()

        def answered(*_):
            response = resource.get_response()
            code = response.get_status_code() if response else 0
            uri = resource.get_uri()
            if code >= 400 and not state and not uri.endswith("/favicon.ico"):
                state["told"] = True
                self.log(f"[network] {code} {self.app.reason(code)}{method} {uri}" + (" (the page)" if is_page() else ""), True)

        def failed(_, error):
            if not is_page() and not state and not error.matches(WebKit.network_error_quark(), WebKit.NetworkError.CANCELLED):
                self.log(f"[network] failed {method} {resource.get_uri()}: {error.message}", True)
        resource.connect("notify::response", answered)
        resource.connect("finished", answered)
        resource.connect("failed", failed)
        resource.connect("failed-with-tls-errors", lambda _, cert, errors: is_page() or self.log(
            f"[network] certificate error for {resource.get_uri()}; not loaded", True))

    def _decide(self, view, decision, kind):
        if kind == WebKit.PolicyDecisionType.RESPONSE:
            response = decision.get_response()
            headers = response.get_http_headers()
            disposition = (headers.get_one("Content-Disposition") if headers else "") or ""
            if disposition.lower().startswith("attachment") or not decision.is_mime_type_supported():
                decision.download()
                return True
            return False
        action = decision.get_navigation_action()
        uri = action.get_request().get_uri()
        scheme = uri.split(":", 1)[0].lower()
        if scheme not in ("http", "https", "file", "about", "data", "blob"):
            # Only web pages; mailto:, tel: and the like would leave the browser.
            decision.ignore()
            return True
        if kind == WebKit.PolicyDecisionType.NEW_WINDOW_ACTION:
            decision.ignore()
            view.load_uri(uri)
            return True
        if scheme != "file":
            return False

        def allowed(reason):
            if reason is None:
                decision.use()
                return
            decision.ignore()
            self.error = reason
            self.log(f"[file] not opened: {uri}: {reason}", True)
            self.loading = False
            self.changed()
        self.app.ask_file(self.name, unquote(urlsplit(uri).path), allowed)
        return True

    def _create(self, view, action):
        view.load_uri(action.get_request().get_uri())  # One page per browser.
        return None

    def _dialog(self, view, dialog):
        message = dialog.get_message()
        kind = dialog.get_dialog_type()
        if kind == WebKit.ScriptDialogType.ALERT:
            self.log(f"[alert] {message}", True)
        elif kind == WebKit.ScriptDialogType.PROMPT:
            self.log(f"[prompt] {message} (answered with the default)", True)
            dialog.prompt_set_text(dialog.prompt_get_default_text() or "")
        else:
            if kind == WebKit.ScriptDialogType.CONFIRM:
                self.log(f"[confirm] {message} (answered OK)", True)
            dialog.confirm_set_confirmed(True)
        return True

    def _permission(self, view, request):
        self.log(f"[permission] refused: {type(request).__name__.replace('PermissionRequest', '').lower()}")
        request.deny()
        return True

    def _crashed(self, view, reason):
        self.error = "the page crashed" + (" (out of memory)" if reason == WebKit.WebProcessTerminationReason.EXCEEDED_MEMORY_LIMIT else "")
        self.log(f"[error] {self.error}", True)
        self.loading = False
        self.changed()

    # ---------------------------------------------------------------- files

    def _choose(self, view, request):
        if self.uploads is not None:
            files, self.uploads = self.uploads, None
            request.select_files(files)
            self.app.send({"event": "uploaded", "b": self.name})
            return True
        number = self.app.keep(request, self.name)
        self.app.send({"event": "choose", "b": self.name, "chooser": number, "multiple": request.get_select_multiple()})
        return True

    def chosen(self, request, files, unseen):
        if files:
            request.select_files(files)
        else:
            if unseen:
                self.log("[upload] the page asked for a file; the agent can give one with the upload action", True)
            request.cancel()

    # ---------------------------------------------------------------- requests

    def do_load(self, m, reply):
        self.error = None
        self.loading = True
        self.url = self.wanted = m["url"]
        self.main_failed = self.showing_error = False
        before = self.view.get_uri()
        self.view.load_uri(m["url"])

        def check():  # Only another place in the same page: nothing loads.
            if not self.view.is_loading() and self.view.get_uri() != before and self.loading:
                self.loading = False
                self.changed()
            return GLib.SOURCE_REMOVE
        if "#" in m["url"]:
            GLib.timeout_add(500, check)
        self.changed()
        reply(self.state())

    def do_navigate(self, m, reply):
        v = self.view
        if m["how"] == "back":
            if not v.can_go_back():
                raise ValueError("no previous page")
            v.go_back()
        elif m["how"] == "forward":
            if not v.can_go_forward():
                raise ValueError("no next page")
            v.go_forward()
        elif m["how"] == "stop":
            v.stop_loading()
        else:
            v.reload()
        reply(self.state())

    def do_eval(self, m, reply):
        def done(view, result):
            try:
                value = view.evaluate_javascript_finish(result)
                reply(value.to_json(0) or "null")
            except GLib.Error as e:
                reply(None, e.message)
        self.view.evaluate_javascript(m["script"], -1, None, None, None, done)

    def do_desktop(self, m, reply):
        self.view.get_settings().set_user_agent(None if m["on"] else PHONE)
        if self.url and self.url != "about:blank":
            self.loading = True
            self.view.reload()
        reply(self.state())

    def do_uploads(self, m, reply):
        self.uploads = m["files"]
        reply(None)

    def do_watched(self, m, reply):
        self.view.set_is_muted(not m["on"])  # No sound from a page no one sees.

    def do_insert(self, m, reply):
        self.view.execute_editing_command_with_argument("InsertText", m["text"])

    def do_focus(self, m, reply):
        self.view.grab_focus()
        reply(None)

    def do_selection(self, m, reply):
        self.do_eval({"script": "(function(){var a=document.activeElement;if(a&&'selectionStart' in a&&a.selectionStart!=a.selectionEnd)"
                                "return a.value.slice(a.selectionStart,a.selectionEnd);return String(getSelection());})()"},
                     lambda value, error=None: reply(json.loads(value) if value else ""))

    def do_screenshot(self, m, reply):
        def done(view, result):
            try:
                texture = view.get_snapshot_finish(result)
                w, h = texture.get_width(), texture.get_height()
                loader = Gdk.TextureDownloader.new(texture)
                loader.set_format(Gdk.MemoryFormat.R8G8B8)
                data, stride = loader.download_bytes()
                picture = GdkPixbuf.Pixbuf.new_from_bytes(data, GdkPixbuf.Colorspace.RGB, False, 8, w, h, stride)
                scale = min(1, m["width"] / w)
                if scale < 1:
                    picture = picture.scale_simple(max(1, round(w * scale)), max(1, round(h * scale)), GdkPixbuf.InterpType.BILINEAR)
                ok, data = picture.save_to_bufferv("jpeg", ["quality"], ["80"])
                reply({"image": "data:image/jpeg;base64," + base64.b64encode(data).decode(),
                       "w": picture.get_width(), "h": picture.get_height()})
            except GLib.Error as e:
                reply(None, e.message)
        self.view.get_snapshot(WebKit.SnapshotRegion.VISIBLE, WebKit.SnapshotOptions.NONE, None, done)

    def close(self):
        self.window.destroy()


class App:
    def __init__(self, channel, data, downloads):
        self.channel = channel
        self.downloads = downloads
        self.pages = {}
        self._kept = {}
        self._count = 0
        self.context = WebKit.WebContext()
        self.context.set_cache_model(WebKit.CacheModel.DOCUMENT_BROWSER)
        languages = [n.split(".")[0].replace("_", "-") for n in GLib.get_language_names() if "." not in n and n != "C"]
        if languages:
            self.context.set_preferred_languages(languages)
        self.session = WebKit.NetworkSession.new(data, os.path.join(data, "cache"))
        self.session.get_cookie_manager().set_persistent_storage(os.path.join(data, "cookies.sqlite"),
                                                                 WebKit.CookiePersistentStorage.SQLITE)
        self.session.connect("download-started", self._download)
        threading.Thread(target=self._read, daemon=True).start()

    # ---------------------------------------------------------------- messages

    def _read(self):
        with self.channel.makefile("r", encoding="utf-8") as lines:
            for line in lines:
                GLib.idle_add(self._handle, json.loads(line), priority=GLib.PRIORITY_DEFAULT)
        os._exit(0)

    def send(self, message):
        try:
            self.channel.sendall((json.dumps(message) + "\n").encode())
        except OSError:
            os._exit(0)

    def _handle(self, m):
        def reply(result, error=None):
            if m.get("id") is not None:
                self.send({"id": m["id"], **({"error": error} if error is not None else {"result": result})})
        method, b = m["m"], m.get("b")
        try:
            if method == "chosen":
                request = self._kept.pop(m["chooser"], None)
                if request:
                    page = self.pages.get(request[1])
                    page.chosen(request[0], m["files"], m.get("unseen")) if page else request[0].cancel()
            elif method == "allowed":
                self._kept.pop(m["question"])[0](m["reason"])
            elif method == "close":
                page = self.pages.pop(b, None)
                if page:
                    page.close()
            elif method in ("watched", "insert", "selection") and b not in self.pages:
                pass
            else:
                if b not in self.pages:
                    self.pages[b] = Page(self, b)
                getattr(self.pages[b], "do_" + method)(m, reply)
        except (ValueError, KeyError, AttributeError, TypeError) as e:
            reply(None, str(e))
        return GLib.SOURCE_REMOVE

    def keep(self, thing, b):
        self._count += 1
        self._kept[self._count] = (thing, b)
        return self._count

    def ask_file(self, b, path, done):
        """Whether a page may open a file is for the background process to say."""
        self.send({"event": "file", "b": b, "question": self.keep(done, b), "path": path})

    @staticmethod
    def reason(code):
        from http import HTTPStatus
        try:
            return HTTPStatus(code).phrase + " "
        except ValueError:
            return ""

    # ---------------------------------------------------------------- downloads

    def _download(self, session, download):
        view = download.get_web_view()
        page = next((p for p in self.pages.values() if p.view is view), None)
        log = page.log if page else (lambda *a: None)
        place = {}

        def decide(_, suggested):
            os.makedirs(self.downloads, exist_ok=True)
            name = re.sub(r'[/\\:*?"<>|\x00-\x1f]', "_", suggested or "") or "download"
            if name.startswith("."):
                name = "download" + name
            base, extension = os.path.splitext(name)
            path, i = os.path.join(self.downloads, name), 0
            while os.path.exists(path):
                i += 1
                path = os.path.join(self.downloads, f"{base} ({i}){extension}")
            place["path"] = path
            uri = download.get_request().get_uri()
            log(f"[download] started {name}" + ("" if uri.startswith(("blob:", "data:")) else f" from {uri}"))
            download.set_destination(path)
            return True

        def finished(_):
            if "failed" not in place and "path" in place:
                log(f"[download] saved {place['path']} ({os.path.getsize(place['path'])} bytes)", True)

        def failed(_, error):
            place["failed"] = True
            log(f"[download] failed {os.path.basename(place.get('path', 'download'))}: {error.message}", True)
        download.connect("decide-destination", decide)
        download.connect("finished", finished)
        download.connect("failed", failed)
        if page:
            page.loading = False
            page.changed()


def main(fd, data, downloads):
    os.environ.pop("WAYLAND_SOCKET", None)
    App(socket.socket(fileno=fd), data, downloads)
    GLib.MainLoop().run()
