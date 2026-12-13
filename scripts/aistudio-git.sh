#!/bin/sh
# GitHub setup for Gemini agents in Google AI Studio's Android container.
# Run it in the same turn as compile_applet (in parallel): the container writes .env with
# GITHUB_TOKEN only while compile_applet runs. Token comes from AI Studio Secrets as GITHUB_TOKEN, declared in .env.example.
#
#   sh scripts/aistudio-git.sh            wait for the token, set up git auth, sync with origin/main,
#                                         print recent commits and open PRs
#   sh scripts/aistudio-git.sh prs        list open PRs
#   sh scripts/aistudio-git.sh api METHOD PATH [JSON_FILE]
#                                         GitHub REST call, e.g. api POST repos/OWNER/REPO/pulls body.json
#   sh scripts/aistudio-git.sh cleanup    delete the saved token and git auth helper
#
# The token is never printed. It is kept in a 0600 file under /tmp (outside the repo) so later
# git and API calls in the same run work after .env disappears.
set -eu

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REPO="${AISTUDIO_REPO:-IssisX/file-manager-GEMINI}"
REMOTE="${AISTUDIO_REMOTE_URL:-https://github.com/$REPO.git}"
API="${AISTUDIO_API:-https://api.github.com}"
WAIT="${AISTUDIO_TOKEN_WAIT:-180}"
TOKEN_FILE="${TMPDIR:-/tmp}/.aistudio-gh-token"
ASKPASS="${TMPDIR:-/tmp}/.aistudio-git-askpass"
export REPO API TOKEN_FILE

die() { echo "FAIL: $*" >&2; exit 1; }

api() { # METHOD PATH [JSON_FILE]; prints the response body
  python3 -I - "$@" <<'PY'
import json, os, sys, urllib.request, urllib.error
method, path = sys.argv[1], sys.argv[2].lstrip("/")
data = open(sys.argv[3], "rb").read() if len(sys.argv) > 3 else None
tok = open(os.environ["TOKEN_FILE"]).read().strip()
req = urllib.request.Request(os.environ["API"].rstrip("/") + "/" + path, data=data, method=method.upper())
req.add_header("Authorization", "Bearer " + tok)
req.add_header("Accept", "application/vnd.github+json")
if data: req.add_header("Content-Type", "application/json")
try:
    with urllib.request.urlopen(req, timeout=30) as r: sys.stdout.write(r.read().decode())
except urllib.error.HTTPError as e:
    sys.stdout.write(e.read().decode()); sys.stderr.write("FAIL: HTTP %d on %s %s\n" % (e.code, method, path)); sys.exit(1)
PY
}

prs() {
  api GET "repos/$REPO/pulls?state=open&per_page=100" | python3 -I -c '
import json, sys
p = json.load(sys.stdin)
print("Open PRs: none" if not p else "Open PRs:")
for x in p: print("  #%d %s [%s]" % (x["number"], x["title"], x["head"]["ref"]))'
}

capture_token() { # wait for .env from compile_applet, save GITHUB_TOKEN without printing it
  [ -s "$TOKEN_FILE" ] && { echo "Token: reusing the one saved earlier in this run"; return; }
  if ! grep -qs '^GITHUB_TOKEN=' "$ROOT/.env.example"; then
    echo "GITHUB_TOKEN=" >> "$ROOT/.env.example"
    echo "Note: added GITHUB_TOKEN= to .env.example. If this run times out, run again with compile_applet."
  fi
  n=0; limit=$((WAIT * 5))
  while [ "$n" -lt "$limit" ]; do
    if [ -f "$ROOT/.env" ]; then
      ( umask 077; sed -n 's/^GITHUB_TOKEN=//p' "$ROOT/.env" | head -1 | tr -d '\r"'"'"' ' > "$TOKEN_FILE.new" )
      if [ -s "$TOKEN_FILE.new" ]; then mv "$TOKEN_FILE.new" "$TOKEN_FILE"; echo "Token: captured"; return; fi
      rm -f "$TOKEN_FILE.new"
    fi
    sleep 0.2; n=$((n + 1))
  done
  die "no GITHUB_TOKEN in .env after ${WAIT}s. Run this in the same turn as compile_applet; if it still fails, the owner must set GITHUB_TOKEN in AI Studio's Secrets panel and press Apply."
}

setup_git() {
  umask 077
  printf '#!/bin/sh\ncase "$1" in\n  *[Uu]sername*) echo x-access-token ;;\n  *) cat "%s" ;;\nesac\n' "$TOKEN_FILE" > "$ASKPASS"
  chmod 700 "$ASKPASS"
  umask 022
  cd "$ROOT"
  if [ ! -d .git ]; then
    # The workspace has the files but no history. Bring in a shallow clone's .git, then make
    # tracked files match main. Differences are saved in a stash; untracked files are left alone.
    tmp="$(mktemp -d)"
    GIT_ASKPASS="$ASKPASS" GIT_TERMINAL_PROMPT=0 git clone -q --depth 50 --no-checkout "$REMOTE" "$tmp/c" \
      || { rm -rf "$tmp"; die "git clone failed (token lacks repo access?)"; }
    mv "$tmp/c/.git" .git; rm -rf "$tmp"
    git config core.askPass "$ASKPASS"
    git reset -q
    if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
      git -c user.name=aistudio -c user.email=aistudio@localhost stash push -q -m "workspace before aistudio-git sync"
      echo "Workspace differed from main in tracked files; saved as stash@{0} (git stash show -p to view)."
    fi
  else
    git config core.askPass "$ASKPASS"
    git remote get-url origin >/dev/null 2>&1 || git remote add origin "$REMOTE"
    GIT_TERMINAL_PROMPT=0 git fetch -q origin main || die "git fetch failed (token lacks repo access?)"
  fi
  git config user.email >/dev/null || { git config user.name "sTiX_ww4"; git config user.email "IssisX@users.noreply.github.com"; }
  echo "Branch: $(git rev-parse --abbrev-ref HEAD)  origin/main: $(git rev-parse --short origin/main)"
  git log -5 --oneline origin/main
}

cleanup() {
  rm -f "$TOKEN_FILE" "$TOKEN_FILE.new" "$ASKPASS"
  git -C "$ROOT" config --unset core.askPass 2>/dev/null || true
  echo "Cleaned up: token and git auth helper removed."
}

case "${1:-setup}" in
  setup) capture_token; setup_git; prs ;;
  prs) prs ;;
  api) shift; [ $# -ge 2 ] || die "usage: api METHOD PATH [JSON_FILE]"; api "$@"; echo ;;
  cleanup) cleanup ;;
  *) die "unknown command: $1 (use setup, prs, api or cleanup)" ;;
esac
