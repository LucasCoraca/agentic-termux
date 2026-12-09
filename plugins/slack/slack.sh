#!/bin/sh
# Slack Web API calls for the Slack plugin. Arguments arrive as $ARG_<NAME>.
set -e
api() { # method [curl args...]
  method=$1; shift
  out=$(curl -sS --max-time 30 -H "Authorization: Bearer $SLACK_BOT_TOKEN" "$@" "https://slack.com/api/$method") || exit 1
  if [ "$(printf '%s' "$out" | jq -r .ok)" != "true" ]; then
    echo "Slack error: $(printf '%s' "$out" | jq -r '.error // .')" >&2
    exit 1
  fi
  printf '%s' "$out"
}
channel_id() { # name or id -> id
  c=${1#\#}
  case $c in
    C[A-Z0-9]*|G[A-Z0-9]*|D[A-Z0-9]*) echo "$c"; return ;;
  esac
  list=$(api conversations.list -G --data-urlencode "types=public_channel,private_channel" -d limit=1000) || exit 1
  printf '%s' "$list" | jq -r --arg n "$c" '.channels[] | select(.name == $n) | .id' | head -n 1
}
case $1 in
  list_channels)
    list=$(api conversations.list -G --data-urlencode "types=public_channel,private_channel" -d limit=1000 -d exclude_archived=true) || exit 1
    printf '%s' "$list" | jq -r '.channels[] | "#\(.name)  \(.id)\(if .is_member then "" else "  (bot not a member)" end)  \(.purpose.value // "" | .[0:80])"'
    ;;
  read_channel)
    id=$(channel_id "$ARG_CHANNEL") || exit 1
    [ -n "$id" ] || { echo "No channel named $ARG_CHANNEL" >&2; exit 1; }
    hist=$(api conversations.history -G -d channel="$id" -d limit="${ARG_LIMIT:-20}") || exit 1
    printf '%s' "$hist" | jq -r '.messages | reverse | .[] | "[\(.ts)] \(.user // .username // .bot_id // "?"): \(.text)\(if .reply_count then "  (\(.reply_count) replies)" else "" end)"'
    ;;
  send_message)
    id=$(channel_id "$ARG_CHANNEL") || exit 1
    [ -n "$id" ] || { echo "No channel named $ARG_CHANNEL" >&2; exit 1; }
    body=$(jq -n --arg c "$id" --arg t "$ARG_TEXT" --arg th "${ARG_THREAD_TS:-}" \
      '{channel: $c, text: $t} + (if $th == "" then {} else {thread_ts: $th} end)')
    sent=$(api chat.postMessage -H "Content-Type: application/json; charset=utf-8" -d "$body") || exit 1
    printf '%s' "$sent" | jq -r '"Posted to \(.channel) at \(.ts)"'
    ;;
  *) echo "unknown action $1" >&2; exit 2 ;;
esac
