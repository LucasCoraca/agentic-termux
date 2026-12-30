"""Keeps values in the system keyring. One JSON request on standard input, one JSON answer on standard output:
nothing private is in an argument list, where other programs could read it."""
import json
import sys

import gi

gi.require_version("Secret", "1")
from gi.repository import GLib, Secret  # noqa: E402

TEXT = Secret.SchemaAttributeType.STRING
SCHEMA = Secret.Schema.new("com.agentic.Desktop", Secret.SchemaFlags.NONE, {"kind": TEXT, "name": TEXT})


def status(_):
    """Whether the keyring can be used right now without asking the user anything."""
    service = Secret.Service.get_sync(Secret.ServiceFlags.LOAD_COLLECTIONS, None)
    keyring = Secret.Collection.for_alias_sync(service, Secret.COLLECTION_DEFAULT, Secret.CollectionFlags.NONE, None)
    return {"ready": bool(keyring) and not keyring.get_locked()}


def load(request):
    """Every value of a kind. A locked keyring asks the user for its password."""
    flags = Secret.SearchFlags.ALL | Secret.SearchFlags.LOAD_SECRETS | Secret.SearchFlags.UNLOCK
    values = {}
    for item in Secret.password_search_sync(SCHEMA, {"kind": request["kind"]}, flags, None):
        value = item.retrieve_secret_sync(None)
        if value:
            values[item.get_attributes()["name"]] = value.get_text()
    return {"values": values}


def save(request):
    names = {"kind": request["kind"], "name": request["name"]}
    if not Secret.password_store_sync(SCHEMA, names, Secret.COLLECTION_DEFAULT, "Agent: " + request["label"], request["value"], None):
        raise RuntimeError("the keyring did not take it")
    return {}


def delete(request):
    Secret.password_clear_sync(SCHEMA, {"kind": request["kind"], "name": request["name"]}, None)
    return {}


if __name__ == "__main__":
    asked = json.load(sys.stdin)
    try:
        answer = {"status": status, "load": load, "save": save, "delete": delete}[asked["op"]](asked)
    except GLib.Error as e:
        answer = {"error": e.message}
    except RuntimeError as e:
        answer = {"error": str(e)}
    json.dump(answer, sys.stdout)
