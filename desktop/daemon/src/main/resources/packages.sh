#!/bin/sh
# Stands in for apt-get, pkg, apt-cache and dpkg-query while a plugin is set up. Plugins are written for
# Termux, where installing needs no administrator; here, only what is missing is installed, after the
# system asked for the password. Everything else these programs would do is left out.
case "${0##*/}" in apt-cache|dpkg-query) exit 0;; esac
[ "$1" = install ] || exit 0
shift
has() { # The real one by its path: this script stands in for its name.
    for package; do
        [ "$(/usr/bin/dpkg-query -W -f '${db:Status-Status}' "$package" 2>/dev/null)" = installed ] || return 1
    done
}
missing=
option=
for name; do
    if [ -n "$option" ]; then option=; continue; fi
    case "$name" in -o) option=1; continue;; -*) continue;; esac
    # Termux's name -> a program that shows it is there, and the package here.
    case "$name" in
        nodejs|nodejs-lts|nodejs-current) program=node; deb="nodejs npm"
            # npm brings some 380 packages more here, and this plugin does without it.
            [ "$PLUGIN_ID" = design3d ] && deb=nodejs;;
        python) program=python3; deb="python3 python3-venv python3-pip";;
        openssh) program=ssh; deb=openssh-client;;
        golang) program=go; deb=golang-go;;
        rust) program=cargo; deb=cargo;;
        ripgrep) program=rg; deb=ripgrep;;
        fd) program=fdfind; deb=fd-find;;
        imagemagick) program=convert; deb=imagemagick;;
        sqlite) program=sqlite3; deb=sqlite3;;
        *) program=$name; deb=$name;;
    esac
    if command -v "$program" >/dev/null 2>&1 || has $deb; then
        echo "$name: already here"
    else
        missing="$missing $deb"
    fi
done
[ -n "$missing" ] || exit 0
if [ ! -x /usr/bin/apt-get ] || ! command -v pkexec >/dev/null 2>&1; then
    echo "Please install these with your system's package manager, then run the setup again:$missing" >&2
    exit 1
fi
echo "Needs the administrator's password to install:$missing"
exec pkexec env DEBIAN_FRONTEND=noninteractive /usr/bin/apt-get install -y -q $missing
