"""The window's web view. There is only one: with WebKitGTK 2.5x a second one in the same program stays 0 by 0 pixels inside.
The side panel shows one thing at a time, so one is enough. Who shows something takes it, and its process ends with that."""
from gi.repository import Gdk

_view = _user = _decide = _loaded = _said = _saved = None


def webkit():
    """Raises ValueError or ImportError where WebKitGTK is not installed."""
    import gi
    gi.require_version("WebKit", "6.0")
    from gi.repository import WebKit
    return WebKit


def _make(WebKit):
    global _view
    settings = WebKit.Settings(enable_html5_local_storage=False, enable_html5_database=False, enable_developer_extras=False,
                               enable_media=False, javascript_can_open_windows_automatically=False)
    session, manager = WebKit.NetworkSession.new_ephemeral(), WebKit.UserContentManager()
    _view = WebKit.WebView(network_session=session, settings=settings, user_content_manager=manager)
    _view.connect("decide-policy", lambda _, decision, kind: _decide(decision, kind) if _user else False)
    _view.connect("load-changed", lambda _, event: _user and _loaded(event))
    _view.connect("context-menu", lambda *_: True)
    manager.connect("script-message-received::app", lambda _, value: _user and _said and _said(value.to_string()))
    manager.register_script_message_handler("app", None)
    session.connect("download-started", lambda _, download: _saved(download) if _user and _saved else download.cancel())


def take(user, decide, loaded, said=None, saved=None, gpu=False, background="#ececec"):
    """The view, for this user from now on. `said` hears `webkit.messageHandlers.app.postMessage(text)` of the page."""
    global _user, _decide, _loaded, _said, _saved
    WebKit = webkit()
    if not _view:
        _make(WebKit)
    if _user is not user:
        parent = _view.get_parent()
        if parent and _user:
            _user.taken()
    _user, _decide, _loaded, _said, _saved = user, decide, loaded, said, saved
    settings = _view.get_settings()
    settings.set_enable_webgl(gpu)
    settings.set_hardware_acceleration_policy(WebKit.HardwareAccelerationPolicy.ALWAYS if gpu else WebKit.HardwareAccelerationPolicy.NEVER)
    color = Gdk.RGBA()
    color.parse(background)
    _view.set_background_color(color)
    return _view


def end(user):
    global _user
    if _user is user:
        _user = None
        _view.terminate_web_process()
