#!/usr/bin/env bash
# Tests for the infra shell scripts: lib.sh (load_conf, check_names) and mode.sh (open, close, revoke, the key lock),
# against a stub gcloud on PATH. Nothing reaches Google; no phone needed.
#
#   bash infra/test_scripts.sh
#
# Plain bash, no framework: each test prints "ok" or "FAIL"; the exit status is non-zero if any failed.
set -uo pipefail

INFRA=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
PASS=0 FAIL=0 OUT="" RC=0

ok() { PASS=$((PASS + 1)); echo "ok    $1"; }
fail() { FAIL=$((FAIL + 1)); echo "FAIL  $1: $2"; printf '%s\n' "$OUT" | sed 's/^/        | /'; }

# check NAME CONDITION-COMMAND...: one assertion about the last run (OUT, RC).
check() { local name=$1; shift; if "$@"; then ok "$name"; else fail "$name" "failed: $*"; fi; }
has() { grep -qF -- "$1" <<<"$OUT"; }
lacks() { ! grep -qF -- "$1" <<<"$OUT"; }
called() { grep -qF -- "$1" "$STUB/calls" 2>/dev/null; }
not_called() { ! called "$1"; }
rc_is() { [[ "$RC" == "$1" ]]; }
rc_not0() { [[ "$RC" != 0 ]]; }

# --- Stub gcloud ---------------------------------------------------------------------------------------------------
# Answers from files in $STUB and logs every call to $STUB/calls. $STUB/fail lists step names (one per line) that
# should fail: svc-describe, policy-read, policy-reread (a read after a set), set-policy, add-binding, sa-binding,
# provider-update. $STUB/set-ignored makes set-iam-policy "succeed" without changing anything.

mkdir -p "$WORK/bin"
cat >"$WORK/bin/gcloud" <<'STUB_EOF'
#!/usr/bin/env bash
set -u
echo "$*" >>"$STUB/calls"
fails() { [[ -f "$STUB/fail" ]] && grep -qxF -- "$1" "$STUB/fail"; }
err() { echo "ERROR: (gcloud) stub failure: $1" >&2; exit 1; }
case "$1 $2 $3" in
  "projects describe "*) echo 123456789012 ;;
  "run services describe")
    fails svc-describe && err "$*"
    python3 -c 'import json, sys
ann = {"run.googleapis.com/invoker-iam-disabled": "true"} if sys.argv[1] == "off" else {}
print(json.dumps({"metadata": {"annotations": ann}, "status": {"url": "https://svc.example.run.app"}}))' \
      "$(cat "$STUB/iam_check" 2>/dev/null || echo on)"
    ;;
  "run services get-iam-policy")
    if [[ -f "$STUB/policy-was-set" ]]; then fails policy-reread && err "$*"; else fails policy-read && err "$*"; fi
    cat "$STUB/policy.json"
    ;;
  "run services set-iam-policy")  # set-iam-policy SERVICE FILE ...
    fails set-policy && err "$*"
    cp "$5" "$STUB/sent.json"
    touch "$STUB/policy-was-set"
    [[ -f "$STUB/set-ignored" ]] || cp "$5" "$STUB/policy.json"
    ;;
  "run services add-iam-policy-binding")
    fails add-binding && err "$*"
    python3 -c 'import json, sys
member = [a.split("=", 1)[1] for a in sys.argv[2:] if a.startswith("--member=")][0]
role = [a.split("=", 1)[1] for a in sys.argv[2:] if a.startswith("--role=")][0]
p = json.load(open(sys.argv[1]))
b = [b for b in p.setdefault("bindings", []) if b["role"] == role] or [p["bindings"].append({"role": role, "members": []}) or p["bindings"][-1]]
b[0]["members"].append(member)
json.dump(p, open(sys.argv[1], "w"))' "$STUB/policy.json" "$@"
    ;;
  "iam service-accounts describe") echo "${4}" ;;
  "iam service-accounts get-iam-policy") cat "$STUB/sa_policy.json" 2>/dev/null || echo '{}' ;;
  "iam service-accounts add-iam-policy-binding" | "iam service-accounts remove-iam-policy-binding")
    fails sa-binding && err "$*"
    ;;
  "iam workload-identity-pools describe") echo ACTIVE ;;
  "iam workload-identity-pools providers")
    if [[ "$4" == describe ]]; then
      [[ -f "$STUB/provider.json" ]] || { echo "ERROR: (gcloud) NOT_FOUND: provider" >&2; exit 1; }
      cat "$STUB/provider.json"
    else
      fails provider-update && err "$*"
    fi
    ;;
  *) err "unexpected call: $*" ;;
esac
STUB_EOF
chmod +x "$WORK/bin/gcloud"

# A good conf: the example with a real-looking project.
sed 's/^PROJECT=.*/PROJECT=example-project-1/' "$INFRA/ownterminal.conf.example" >"$WORK/good.conf"

# fresh_stub: a new, empty stub state.
fresh_stub() {
  STUB=$(mktemp -d "$WORK/stub.XXXX")
  export STUB
}

# in_mode SNIPPET [STDIN]: runs SNIPPET in a new bash with mode.sh sourced (functions only), the stub gcloud first on
# PATH and the good conf. Sets OUT (stdout+stderr) and RC.
in_mode() {
  OUT=$(PATH="$WORK/bin:$PATH" OWN_TERMINAL_CONF="$WORK/good.conf" XDG_RUNTIME_DIR="$WORK" \
    bash -c '. "$1"; eval "$2"' _ "$INFRA/mode.sh" "$1" 2>&1 <<<"${2:-}")
  RC=$?
}

# with_conf TEXT SNIPPET: writes TEXT as the conf, sources lib.sh in a new bash, runs SNIPPET. Sets OUT and RC.
with_conf() {
  printf '%s' "$1" >"$WORK/t.conf"
  OUT=$(cd "$WORK" && OWN_TERMINAL_CONF="$WORK/t.conf" bash -c '. "$1"; eval "$2"' _ "$INFRA/lib.sh" "${2:-:}" 2>&1)
  RC=$?
}

GOOD_CONF=$(cat "$WORK/good.conf")
# conf_with KEY=VALUE: the good conf with that key's line replaced (or removed when VALUE is "-").
conf_with() {
  local key=${1%%=*}
  if [[ "$1" == *=- ]]; then grep -v "^$key=" <<<"$GOOD_CONF"
  else sed "s|^$key=.*|$(sed 's/[|&\\]/\\&/g' <<<"$1")|" <<<"$GOOD_CONF"; fi
}

SA="serviceAccount:ownterminal-test-invoker@example-project-1.iam.gserviceaccount.com"
OPEN_POLICY='{"version": 1, "etag": "BwOPEN=", "bindings": [{"role": "roles/run.invoker", "members": ["allUsers", "'"$SA"'"]}]}'

echo "== lib.sh load_conf"

with_conf "$GOOD_CONF" 'echo "$PROJECT|$REGION|$SERVICE_PREFIX|$(pool_id test)|$(invoker_sa live)"'
check "the example conf loads" rc_is 0
check "  and its names derive" has "example-project-1|europe-west2|ownterminal-backend-|ownterminal-test-devices|ownterminal-live-invoker@example-project-1.iam.gserviceaccount.com"

with_conf "$(conf_with 'REGION="europe-west2"' | sed 's/$/\r/')"$'\n# trailing comment' 'echo "[$REGION]"'
check "quotes and CRLF line ends are stripped" has "[europe-west2]"

with_conf "$(conf_with "PROJECT=\$(touch $WORK/pwned-dollar)")" 'printf "%s\n" "$PROJECT"'
check "\$(...) in a value is not run" test ! -e "$WORK/pwned-dollar"
check "  and is kept as plain text" has "\$(touch $WORK/pwned-dollar)"
with_conf "$(conf_with "PROJECT=\$(touch $WORK/pwned-dollar)")" 'check_names test'
check "  and check_names refuses it" rc_not0
check "  (still not run)" test ! -e "$WORK/pwned-dollar"

with_conf "$(conf_with "REGION=\`touch $WORK/pwned-tick\`")" 'printf "%s\n" "$REGION"'
check "a backtick value is not run" test ! -e "$WORK/pwned-tick"
check "  and is kept as plain text" has "\`touch $WORK/pwned-tick\`"

with_conf "$(conf_with "PROVIDER_ID=\"\$(touch $WORK/pwned-quoted)\"")" 'printf "%s\n" "$PROVIDER_ID"'
check "a quoted \$(...) value is not run" test ! -e "$WORK/pwned-quoted"

with_conf "$GOOD_CONF"$'\n'"touch $WORK/pwned-line" 'echo loaded'
check "a bare command line is refused" rc_not0
check "  with a reason" has "expected KEY=value"
check "  and not run" test ! -e "$WORK/pwned-line"

with_conf "$GOOD_CONF"$'\n'"PROJECT=x; touch $WORK/pwned-semi" 'echo loaded'
check "a value with ; is not run" test ! -e "$WORK/pwned-semi"

with_conf "$GOOD_CONF"$'\n'"export PROJECT=other" 'echo loaded'
check "export KEY=value is refused" rc_not0

with_conf "$GOOD_CONF"$'\n'"PATH=/nowhere" 'echo loaded'
check "an unknown key is refused" rc_not0
check "  and named" has "unknown setting PATH"
check "  before anything runs" lacks "loaded"

with_conf "$GOOD_CONF"$'\n'"project=lower" 'echo loaded'
check "a lowercase key is refused" rc_not0

with_conf "$(conf_with SERVICE_PREFIX=-)" 'echo loaded'
check "a missing key is refused" rc_not0
check "  and named" has "SERVICE_PREFIX is not set"

with_conf "$(conf_with PROVIDER_ID=)" 'echo loaded'
check "an empty value is refused" has "PROVIDER_ID is not set"

printf '%s' "$(conf_with PROJECT=-)" >"$WORK/t.conf"
OUT=$(PROJECT=from-the-environment OWN_TERMINAL_CONF="$WORK/t.conf" bash -c '. "$1"; echo loaded' _ "$INFRA/lib.sh" 2>&1)
RC=$?
check "a key missing from the conf isn't taken from the environment" has "PROJECT is not set"

with_conf "$(conf_with 'POOL_ID_PATTERN=ownterminal-devices')" 'echo loaded'
check "a pattern without {target} is refused" has "POOL_ID_PATTERN must contain {target}"

OUT=$(OWN_TERMINAL_CONF="$WORK/none.conf" bash -c '. "$1"; echo loaded' _ "$INFRA/lib.sh" 2>&1)
RC=$?
check "a missing conf file is refused" rc_not0

echo "== lib.sh check_names"

with_conf "$GOOD_CONF" 'check_names test && check_names live && echo names-ok'
check "the example names pass" has "names-ok"
for bad in "PROJECT=My_Project" "PROJECT=abc" "PROJECT=example-project-" "PROJECT=1example-project" \
  "PROJECT=example-project-1 --impersonate-service-account=x" "REGION=europe west2" "REGION=../europe-west2" \
  "REGION=EUROPE-WEST2" "SERVICE_PREFIX=Ownterminal-backend-" "SERVICE_PREFIX=ownterminal backend-" "SERVICE_PREFIX=-ownterminal-" \
  "SERVICE_PREFIX=ownterminal-backend-/../" "SERVICE_PREFIX=$(printf 'a%.0s' {1..46})"; do
  with_conf "$(conf_with "$bad")" 'check_names test && echo names-ok'
  check "check_names refuses $bad" lacks "names-ok"
done

echo "== mode.sh close_svc (called as switch does: close_svc ... || echo ...)"

SWITCH_CLOSE='close_svc test || echo "(left it open)"; echo "after close: rc $?"'

fresh_stub; echo "$OPEN_POLICY" >"$STUB/policy.json"; echo policy-read >"$STUB/fail"
in_mode "$SWITCH_CLOSE"
check "failed policy read: exits non-zero" rc_not0
check "  without saying CLOSED" lacks "CLOSED"
check "  and stops the script" lacks "after close"
check "  without writing a policy" not_called "set-iam-policy"

fresh_stub; echo '{"bindings": [' >"$STUB/policy.json"
in_mode "$SWITCH_CLOSE"
check "unparsable policy: exits non-zero" rc_not0
check "  without saying CLOSED" lacks "CLOSED"
check "  without writing a policy" not_called "set-iam-policy"

fresh_stub; echo "$OPEN_POLICY" >"$STUB/policy.json"; echo set-policy >"$STUB/fail"
in_mode "$SWITCH_CLOSE"
check "failed set-iam-policy: exits non-zero" rc_not0
check "  without saying CLOSED" lacks "CLOSED"

fresh_stub; echo "$OPEN_POLICY" >"$STUB/policy.json"; echo policy-reread >"$STUB/fail"
in_mode "$SWITCH_CLOSE"
check "failed re-read after the set: exits non-zero" rc_not0
check "  without saying CLOSED" lacks "CLOSED"

fresh_stub; echo "$OPEN_POLICY" >"$STUB/policy.json"; touch "$STUB/set-ignored"
in_mode "$SWITCH_CLOSE"
check "invokers still there after the set: exits non-zero" rc_not0
check "  and says so" has "still has invokers"
check "  without saying CLOSED" lacks "CLOSED"

fresh_stub; echo svc-describe >"$STUB/fail"; echo "$OPEN_POLICY" >"$STUB/policy.json"
in_mode "$SWITCH_CLOSE"
check "failed service read: exits non-zero" rc_not0
check "  without writing a policy" not_called "set-iam-policy"

fresh_stub; echo "$OPEN_POLICY" >"$STUB/policy.json"
in_mode "$SWITCH_CLOSE"
check "successful close: rc 0" rc_is 0
check "  says CLOSED" has "ownterminal-backend-test: CLOSED, removed "
check "  and who was removed" eval 'has "$SA" && has "allUsers"'
check "  sends \"bindings\": [] with the etag it read" python3 -c '
import json, sys
p = json.load(open(sys.argv[1]))
sys.exit(not (p["bindings"] == [] and p["etag"] == "BwOPEN=" and "\"bindings\": []" in open(sys.argv[1]).read()))' \
  "$STUB/sent.json"
check "  to the test service only" called "run services set-iam-policy ownterminal-backend-test "

fresh_stub
echo '{"etag": "e", "bindings": [{"role": "roles/run.admin", "members": ["user:a@example.com"]}, {"role": "roles/run.servicesInvoker", "members": ["allAuthenticatedUsers"]}]}' >"$STUB/policy.json"
in_mode "$SWITCH_CLOSE"
check "close keeps other roles and drops run.servicesInvoker" python3 -c '
import json, sys
sys.exit(json.load(open(sys.argv[1]))["bindings"] != [{"role": "roles/run.admin", "members": ["user:a@example.com"]}])' \
  "$STUB/sent.json"

fresh_stub; echo '{"etag": "e", "version": 1}' >"$STUB/policy.json"
in_mode "$SWITCH_CLOSE"
check "already closed: rc 0" rc_is 0
check "  says already CLOSED" has "already CLOSED"
check "  without writing a policy" not_called "set-iam-policy"

fresh_stub; echo '{"etag": "e", "bindings": [{"role": "roles/run.invoker", "members": ["allUsers"]}]}' >"$STUB/policy.json"
in_mode 'close_svc live || echo "(left it open)"' "no"
check "live close not confirmed: returns 1 to the caller" has "(left it open)"
check "  says Not closed" has "Not closed."
check "  without writing a policy" not_called "set-iam-policy"

fresh_stub; echo '{"etag": "e", "bindings": [{"role": "roles/run.invoker", "members": ["allUsers"]}]}' >"$STUB/policy.json"
in_mode 'close_svc live' "close live"
check "live close confirmed: closes live" has "ownterminal-backend-live: CLOSED, removed allUsers."

fresh_stub; echo "$OPEN_POLICY" >"$STUB/policy.json"; echo off >"$STUB/iam_check"
in_mode "$SWITCH_CLOSE"
check "IAM check off: close warns" has "invoker IAM check turned OFF"
check "  and doesn't say CLOSED" lacks "CLOSED"
check "  but still strips IAM" called "set-iam-policy"

fresh_stub; echo '{"etag": "e"}' >"$STUB/policy.json"; echo off >"$STUB/iam_check"
in_mode "$SWITCH_CLOSE"
check "IAM check off, no invokers: not 'already CLOSED'" lacks "already CLOSED"
check "  but still PUBLIC" has "still PUBLIC"

echo "== mode.sh open_svc"

fresh_stub; echo '{"etag": "e"}' >"$STUB/policy.json"
in_mode 'open_svc test || echo "open returned $?"'
check "open: rc 0" rc_is 0
check "  adds the invoker service account" called "--member=$SA --role=roles/run.invoker"
check "  says OPEN" has "ownterminal-backend-test: OPEN to enrolled phones"
check "  notes that no phone can sign in yet" has "no phone can sign in for test yet"

fresh_stub; echo '{"etag": "e"}' >"$STUB/policy.json"; echo add-binding >"$STUB/fail"
in_mode 'open_svc test || echo "open returned $?"; echo "after open"'
check "failed add-binding: exits non-zero" rc_not0
check "  without saying OPEN" lacks "OPEN to enrolled phones"
check "  and stops the script" lacks "after open"

fresh_stub; echo '{"etag": "e"}' >"$STUB/policy.json"; echo off >"$STUB/iam_check"
in_mode 'open_svc test'
check "IAM check off: open warns" has "invoker IAM check turned OFF"

fresh_stub; echo '{"etag": "e"}' >"$STUB/policy.json"
in_mode 'open_svc test --public || echo "open returned $?"; echo "after open"'
check "open --public: refused (non-zero)" rc_not0
check "  as an unknown option" has "unknown option --public"
check "  with usage" has "infra/mode.sh open"
check "  and stops the script" lacks "after open"
check "  without touching IAM" eval '! called "add-iam-policy-binding"'

fresh_stub; echo '{"etag": "e", "bindings": [{"role": "roles/run.invoker", "members": ["allUsers"]}]}' >"$STUB/policy.json"
in_mode 'open_svc test'
check "open on a PUBLIC service: warns still PUBLIC" has "still PUBLIC"

echo "== mode.sh revoke"

KID=phone-8-0123456789
fresh_stub
echo '{"state": "ACTIVE", "oidc": {"issuerUri": "https://ownterminal-test-devices.invalid", "jwksJson": "not json"}}' \
  >"$STUB/provider.json"
python3 -c 'import json, sys
print(json.dumps({"bindings": [{"role": "roles/iam.workloadIdentityUser", "members": [
  "principal://iam.googleapis.com/projects/123456789012/locations/global/workloadIdentityPools/ownterminal-test-devices/subject/" + sys.argv[1]]}]}))' \
  "$KID" >"$STUB/sa_policy.json"
in_mode "revoke test $KID" "y"
check "revoke with an unreadable key list: exits non-zero" rc_not0
check "  says why" has "key list doesn't pass the checks"
check "  doesn't say Revoked" lacks "Revoked"
check "  and leaves the binding" not_called "remove-iam-policy-binding"

echo "== mode.sh enrol/revoke lock"

fresh_stub
LOCK="$WORK/ownterminal-keys-example-project-1-test.lock"
exec {held}>>"$LOCK"
flock -n "$held" || { echo "FAIL  can't take the test lock"; exit 1; }
in_mode "enrol test --jwk-file $WORK/none.json"
check "enrol while another holds the lock: exits non-zero" rc_not0
check "  says another one is running" has "another enrol/revoke for test is running"
check "  before any gcloud call" test ! -s "$STUB/calls"
in_mode "revoke test $KID"
check "revoke while another holds the lock: says another one is running" has "another enrol/revoke for test is running"
in_mode "lock_keys live && echo got-live-lock"
check "the lock is per target" has "got-live-lock"
exec {held}>&-
in_mode "lock_keys test && echo got-test-lock"
check "the lock is free again once released" has "got-test-lock"

echo "== bash -n"
for f in "$INFRA"/*.sh; do
  OUT=$(bash -n "$f" 2>&1); RC=$?
  check "bash -n $(basename "$f")" rc_is 0
done

echo
echo "$PASS passed, $FAIL failed"
((FAIL == 0))
