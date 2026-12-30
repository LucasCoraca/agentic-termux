"""The switch for answers with cards, charts and forms."""
from gi.repository import Adw

from .settings import SettingsDialog


def _part(dialog, page):
    group = Adw.PreferencesGroup(title="Answers")
    row = dialog.switch(group, "Rich UI (OpenUI)", "Let the agent answer with cards, tables, charts and forms", "openUi")
    page.add(group)
    return lambda settings: row.set_active(settings["openUi"])


SettingsDialog.parts.append(_part)
