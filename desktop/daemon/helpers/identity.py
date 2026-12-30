"""Checks that whoever sits here is the user, with the computer's own sign-in check (PAM): password, fingerprint,
whatever is set up. Talks in JSON lines: {"prompt"} is answered with {"answer"}, {"info"} is only shown, {"result"}
is ok, wrong or unavailable. Needs no privileges: PAM's own helper lets users check their own password."""
import ctypes
import ctypes.util
import json
import os
import pwd
import sys

OK, CONV_ERR = 0, 19
# No such module, service failure, system failure, sign-in data out of reach: there is nothing to check with.
UNAVAILABLE = {1, 2, 3, 4, 9, 28}
# What polkit's password dialogs use; the others are for systems without polkit.
SERVICES = ("polkit-1", "sudo", "login")


class Message(ctypes.Structure):
    _fields_ = [("style", ctypes.c_int), ("text", ctypes.c_char_p)]


class Response(ctypes.Structure):
    _fields_ = [("text", ctypes.c_void_p), ("code", ctypes.c_int)]


CONVERSE = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.c_int, ctypes.POINTER(ctypes.POINTER(Message)),
                            ctypes.POINTER(ctypes.POINTER(Response)), ctypes.c_void_p)


class Conversation(ctypes.Structure):
    _fields_ = [("function", CONVERSE), ("data", ctypes.c_void_p)]


def say(**message):
    print(json.dumps(message), flush=True)


def check():
    name = ctypes.util.find_library("pam")
    folder = os.environ.get("AGENTIC_PAM_DIR")  # For tests.
    folders = [folder] if folder else ["/etc/pam.d", "/usr/lib/pam.d"]
    service = next((s for s in SERVICES if any(os.path.exists(os.path.join(f, s)) for f in folders)), None)
    if not name or not service:
        return "unavailable"
    pam = ctypes.CDLL(name)
    libc = ctypes.CDLL(None)
    libc.calloc.restype = ctypes.c_void_p
    libc.calloc.argtypes = [ctypes.c_size_t, ctypes.c_size_t]
    libc.strdup.restype = ctypes.c_void_p

    def converse(count, messages, responses, _):
        replies = ctypes.cast(libc.calloc(count, ctypes.sizeof(Response)), ctypes.POINTER(Response))
        for i in range(count):
            message = messages[i].contents
            text = (message.text or b"").decode(errors="replace")
            if message.style in (1, 2):
                say(prompt=text, hidden=message.style == 1)
                line = sys.stdin.readline()
                if not line:
                    return CONV_ERR  # The dialog was closed.
                replies[i].text = libc.strdup(json.loads(line)["answer"].encode())
            else:
                say(info=text)
        responses[0] = replies
        return OK

    conversation = Conversation(CONVERSE(converse), None)
    handle = ctypes.c_void_p()
    user = pwd.getpwuid(os.getuid()).pw_name.encode()
    if folder:
        code = pam.pam_start_confdir(service.encode(), user, ctypes.byref(conversation), folder.encode(), ctypes.byref(handle))
    else:
        code = pam.pam_start(service.encode(), user, ctypes.byref(conversation), ctypes.byref(handle))
    if code != OK:
        return "unavailable"
    code = pam.pam_authenticate(handle, 0)
    pam.pam_end(handle, code)
    return "ok" if code == OK else "unavailable" if code in UNAVAILABLE else "wrong"


if __name__ == "__main__":
    say(result=check())
