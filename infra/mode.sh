#!/usr/bin/env bash
# Switch the card-payment setup between TEST and LIVE, choose which phones may use it, or inspect it.
#
#   infra/mode.sh status [--no-phone]          each backend: PUBLIC / OPEN (phones: n/8) / CLOSED, its invoker IAM
#                                              check, last kill-switch event, app version on the phone (over adb)
#   infra/mode.sh open  test|live [--public]   let enrolled phones call the backend (adds the target's invoker service
#                                              account); --public lets ANYONE call it (allUsers: migration only; live
#                                              asks first)
#   infra/mode.sh close test|live              nobody can call it: removes every member of roles/run.invoker and
#                                              roles/run.servicesInvoker (closing live asks first)
#   infra/mode.sh devices test|live            enrolled phone keys, whether each may sign in, slots used (max 8)
#   infra/mode.sh enrol test|live [IP:PORT] [--debug] [--jwk-file FILE]
#                                              read the phone's public key over adb (or from FILE, same format) and
#                                              allow it to sign in; --debug: the debug app's key (test only). Asks first
#   infra/mode.sh revoke test|live KID         remove a phone's key and its binding. Asks first
#   infra/mode.sh install test|live [IP:PORT]  install the already-built release APK (checks it is a <target> build)
#   infra/mode.sh switch  test|live [IP:PORT] [--keep-other]
#                                              build (android/release.sh, asks for the keystore password), open the
#                                              target backend, install on the phone, offer to enrol the phone if its
#                                              key isn't enrolled, then close the other backend unless --keep-other
#
# How access works: each backend is a private Cloud Run service. A phone signs a short JWT with its own key (kept in
# the Android Keystore), swaps it at Google STS for a token of the target's invoker service account, and calls the
# backend with a Google ID token. "open" lets that service account call the backend; "close" lets nobody (requests
# are then refused by Google before they reach the backend, and aren't billed). The budget kill switch does the same.
# Names come from infra/ownterminal.conf (copy infra/ownterminal.conf.example). Run in your own terminal: switch/install/enrol
# need the phone (Wireless debugging or USB; with several attached, choose one with ANDROID_SERIAL=<serial>), switch
# needs the keystore password.
#
# Errors: every step that can fail is checked explicitly (`|| die ...`), not left to `set -e`. Bash ignores `set -e`
# inside a function called from an `if`, `&&` or `||` (switch runs `close_svc ... || echo ...`), and inside `$(...)`,
# so an unchecked failure there would run on and could report CLOSED for a service that is still open.
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

ROOT=$(cd "$INFRA_DIR/.." && pwd)
APK="$ROOT/android/app/build/outputs/apk/release/app-release.apk"
PKG=uk.ownterminal.app
PKG_DEBUG=uk.ownterminal.app.debug
JWKS=(python3 "$INFRA_DIR/jwks.py")
INVOKER_ROLES=(roles/run.invoker roles/run.servicesInvoker)
WIF_ROLE=roles/iam.workloadIdentityUser
MAX_KEYS=8
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

other() { [[ "$1" == live ]] && echo test || echo live; }

usage() { awk 'NR == 1 { next } /^#/ { sub(/^# ?/, ""); print; next } { exit }' "${BASH_SOURCE[0]}"; }

# confirm <target> <phrase> <question>: live needs the phrase typed in full, test a "y".
confirm() {
  local ans
  if [[ "$1" == live ]]; then
    read -r -p "$3 Type '$2' to confirm: " ans || ans=""
    [[ "$ans" == "$2" ]]
  else
    read -r -p "$3 [y/N] " ans || ans=""
    [[ "$ans" == [yY] ]]
  fi
}

# --- Cloud Run service -------------------------------------------------------------------------------------------

svc_policy() {
  gcloud run services get-iam-policy "$(service_name "$1")" --region="$REGION" --project="$PROJECT" --format=json
}

# Reads an IAM policy (JSON) on stdin; prints "<role> <member>" for every member of the invoker roles.
invoker_members() {
  python3 -c '
import json, sys
roles = set(sys.argv[1:])
for b in json.load(sys.stdin).get("bindings", []):
    if b.get("role") in roles:
        for m in b.get("members", []):
            print(b["role"], m)
' "${INVOKER_ROLES[@]}"
}

# Prints "<url> <on|off>": the service URL and whether Cloud Run checks invoker IAM (off = public whatever IAM says).
svc_info() {
  gcloud run services describe "$(service_name "$1")" --region="$REGION" --project="$PROJECT" --format=json |
    python3 -c '
import json, sys
d = json.load(sys.stdin)
a = d.get("metadata", {}).get("annotations", {})
print(d.get("status", {}).get("url", "-"), "off" if a.get("run.googleapis.com/invoker-iam-disabled") == "true" else "on")
'
}

# iam_check <t>: prints on|off (see svc_info), and a warning when it is off: Cloud Run then lets anyone call the
# service whatever its IAM policy says, so open/close (and the kill switch) change nothing that matters.
iam_check() {
  local info url iam svc
  svc=$(service_name "$1")
  info=$(svc_info "$1") || die "can't read $svc"
  read -r url iam <<<"$info"
  [[ "$iam" == on || "$iam" == off ]] || die "can't tell whether $svc checks invoker IAM"
  if [[ "$iam" == off ]]; then
    {
      echo "WARNING: $svc has its invoker IAM check turned OFF (--no-invoker-iam-check): ANYONE can call it, whatever"
      echo "         its IAM policy says, so IAM (this script, the kill switch) can't lock it. Turn the check back on:"
      echo "         gcloud run services update $svc --invoker-iam-check --region=$REGION --project=$PROJECT"
    } >&2
  fi
  echo "$iam"
}

has_member() { awk -v m="$2" '$2 == m { f = 1 } END { exit !f }' <<<"$1"; }
is_public() { has_member "$1" allUsers || has_member "$1" allAuthenticatedUsers; }

# --- Phone keys (provider JWKS) and bindings ----------------------------------------------------------------------

# Loads the target's provider: PROV_STATE ("" if there is none), PROV_DISABLED (true/false), PROV_ISSUER, and its key
# set in $TMP/<t>.jwks (empty file = no keys).
load_provider() {
  local t=$1 out rc
  PROV_STATE="" PROV_DISABLED=false PROV_ISSUER=""
  : >"$TMP/$t.jwks"
  out=$(gc_read iam workload-identity-pools providers describe "$PROVIDER_ID" --workload-identity-pool="$(pool_id "$t")" \
    --location=global --project="$PROJECT" --format=json) || { rc=$?; [[ $rc -eq 3 ]] || exit "$rc"; return 0; }
  out=$(python3 -c '
import json, sys
d = json.load(sys.stdin)
with open(sys.argv[1], "w", encoding="utf-8") as f:
    f.write((d.get("oidc") or {}).get("jwksJson") or "")
print(d.get("state", "-"), "true" if d.get("disabled") else "false", (d.get("oidc") or {}).get("issuerUri", "-"))
' "$TMP/$t.jwks" <<<"$out") || die "can't read provider $PROVIDER_ID of pool $(pool_id "$t")"
  read -r PROV_STATE PROV_DISABLED PROV_ISSUER <<<"$out"
}

provider_usable() { [[ "$PROV_STATE" == ACTIVE && "$PROV_DISABLED" == false ]]; }

# wait_for_provider <t> enabled|disabled: after an upload, re-reads the provider until it shows $TMP/new.jwks (enabled)
# or is disabled. Reads lag writes by a few seconds. Returns 1 after ~30 s.
wait_for_provider() {
  local t=$1 want=$2 i d
  for i in 1 2 3 4 5 6 7 8 9 10; do
    sleep 3
    load_provider "$t"
    if [[ "$want" == disabled ]]; then
      if [[ "$PROV_DISABLED" == true ]]; then return 0; fi
    elif provider_usable; then
      d=$("${JWKS[@]}" diff "$TMP/new.jwks" "$TMP/$t.jwks") || die "can't compare the provider's key list (reason above)"
      if [[ -z "$d" ]]; then return 0; fi
    fi
  done
  return 1
}

provider_summary() {
  if [[ -z "$PROV_STATE" ]]; then echo "not created yet (the first enrol creates it)"
  elif [[ "$PROV_STATE" != ACTIVE ]]; then echo "$PROV_STATE"
  elif [[ "$PROV_DISABLED" == true ]]; then echo "DISABLED (no key can sign in)"
  else echo "ACTIVE"; fi
}

# lock_keys <t>: enrol and revoke each read the provider's whole key list, change it and upload it whole (the API has
# no etag for it), so two running at once for the same target could silently drop one change. This lock makes the
# second one stop straight away. It covers this computer only; the read-back after each upload (wait_for_provider)
# notices most clashes with another one. Held until the script exits.
lock_keys() {
  local f="${XDG_RUNTIME_DIR:-/tmp}/ownterminal-keys-$PROJECT-$1.lock"
  if ! command -v flock >/dev/null; then
    echo "Note: flock not found, so another enrol/revoke for $1 isn't locked out; run one at a time." >&2
    return 0
  fi
  exec {KEYS_LOCK_FD}>>"$f" || die "can't open the lock file $f"
  flock -n "$KEYS_LOCK_FD" || die "another enrol/revoke for $1 is running (lock $f); try again when it has finished"
}

# "kid<TAB>thumbprint" lines for the keys in a set file.
list_keys() { "${JWKS[@]}" list "$1"; }
count_keys() {
  local keys
  keys=$(list_keys "$1") || die "the key list $1 doesn't pass the checks (reason above)"
  grep -c . <<<"$keys" || true
}

# Number of keys that can sign in now (0 while the provider is missing or disabled). Call load_provider first.
usable_keys() { if provider_usable; then count_keys "$TMP/$1.jwks"; else echo 0; fi; }

invoker_sa_exists() {
  local rc
  gc_read iam service-accounts describe "$(invoker_sa "$1")" --project="$PROJECT" --format='value(email)' >/dev/null \
    || { rc=$?; [[ $rc -eq 3 ]] || exit "$rc"; return 1; }
}

# Prints the subjects (kids) of this target's pool that may impersonate the invoker SA, one per line, and any other
# member of the SA's policy as "OTHER <role> <member>".
bound_subjects() {
  local t=$1 out
  invoker_sa_exists "$t" || die "no service account $(invoker_sa "$t"); run: infra/device-auth.sh setup $t"
  out=$(gcloud iam service-accounts get-iam-policy "$(invoker_sa "$t")" --project="$PROJECT" --format=json) \
    || die "can't read the IAM policy of $(invoker_sa "$t")"
  python3 -c '
import json, sys
role, prefix = sys.argv[1], sys.argv[2]
for b in json.load(sys.stdin).get("bindings", []):
    for m in b.get("members", []):
        if b.get("role") == role and m.startswith(prefix) and "/" not in m[len(prefix):]:
            print(m[len(prefix):])
        else:
            print("OTHER", b.get("role"), m)
' "$WIF_ROLE" "$(principal_for "$t" "")" <<<"$out"
}

# --- Commands ------------------------------------------------------------------------------------------------------

open_svc() {
  local t=${1:-} public=false svc sa members n
  check_target "$t"
  check_names "$t"
  [[ "${2:-}" == --public ]] && public=true
  [[ -z "${2:-}" || $public == true ]] || die "unknown option ${2:-}"
  svc=$(service_name "$t")
  iam_check "$t" >/dev/null
  if $public; then
    if [[ "$t" == live ]]; then
      confirm live "open live --public" "This lets ANYONE reach the LIVE backend (only its own token check is left)." \
        || die "not confirmed; nothing changed"
    fi
    gcloud run services add-iam-policy-binding "$svc" --region="$REGION" --project="$PROJECT" \
      --member=allUsers --role=roles/run.invoker --quiet >/dev/null || die "couldn't add allUsers to $svc"
    echo "$svc: PUBLIC (allUsers; for the migration to phone keys only). Takes effect within ~1 minute."
    echo "Undo with: infra/mode.sh close $t && infra/mode.sh open $t"
    return
  fi
  sa=$(invoker_sa "$t")
  invoker_sa_exists "$t" || die "no service account $sa; run: infra/device-auth.sh setup $t"
  gcloud run services add-iam-policy-binding "$svc" --region="$REGION" --project="$PROJECT" \
    --member="serviceAccount:$sa" --role=roles/run.invoker --quiet >/dev/null || die "couldn't add $sa to $svc"
  echo "$svc: OPEN to enrolled phones (via $sa). Takes effect within ~1 minute."
  members=$(svc_policy "$t" | invoker_members) || die "can't read the IAM policy of $svc back"
  if is_public "$members"; then
    echo "WARNING: $svc is still PUBLIC (allUsers). To make it phones-only: infra/mode.sh close $t && infra/mode.sh open $t"
  fi
  project_number >/dev/null
  load_provider "$t"
  n=$(usable_keys "$t") || die "can't count the keys of $t"
  ((n > 0)) || echo "Note: no phone can sign in for $t yet (infra/mode.sh enrol $t)"
}

close_svc() {
  local t=${1:-} svc policy members after iam
  check_target "$t"
  check_names "$t"
  svc=$(service_name "$t")
  iam=$(iam_check "$t") || exit 1  # iam_check said why
  policy=$(svc_policy "$t") || die "can't read the IAM policy of $svc; nothing changed"
  members=$(invoker_members <<<"$policy") || die "can't parse the IAM policy of $svc; nothing changed"
  if [[ -z "$members" ]]; then
    if [[ "$iam" == on ]]; then
      echo "$svc: already CLOSED (nobody may call it)"
    else
      echo "$svc: no invokers in IAM, but still PUBLIC (invoker IAM check off; see the warning above)"
    fi
    return 0
  fi
  if [[ "$t" == live ]]; then
    echo "LIVE may now be called by: $(awk '{ print $2 }' <<<"$members" | sort -u | paste -sd' ')"
    # The only non-zero return: the caller (switch) may carry on and say it left the service open.
    confirm live "close live" "Closing LIVE stops all real card payments from the app." || { echo "Not closed."; return 1; }
  fi
  python3 -c '
import json, sys
roles = set(sys.argv[1:])
p = json.load(sys.stdin)
# Always send "bindings", even empty: gcloud only updates the fields present in the file (update mask).
p["bindings"] = [b for b in p.get("bindings", []) if b.get("role") not in roles]
json.dump(p, sys.stdout)
' "${INVOKER_ROLES[@]}" <<<"$policy" >"$TMP/$t.policy.json" || die "can't build the new IAM policy of $svc; nothing changed"
  # The policy carries the etag we read, so a change made in between makes this fail instead of being overwritten.
  gcloud run services set-iam-policy "$svc" "$TMP/$t.policy.json" --region="$REGION" --project="$PROJECT" \
    --quiet >/dev/null || die "couldn't set the IAM policy of $svc; it may still be open (check: infra/mode.sh status)"
  after=$(svc_policy "$t" | invoker_members) \
    || die "set the IAM policy of $svc but can't read it back; check: infra/mode.sh status"
  [[ -z "$after" ]] || die "$svc still has invokers: $after"
  if [[ "$iam" == off ]]; then
    echo "$svc: removed $(awk '{ print $2 }' <<<"$members" | sort -u | paste -sd' ') from IAM, but still PUBLIC" \
      "(invoker IAM check off; see the warning above)."
    return 0
  fi
  echo "$svc: CLOSED, removed $(awk '{ print $2 }' <<<"$members" | sort -u | paste -sd' ')."
  echo "Takes effect within ~1 minute; requests are then refused by Google before reaching the backend."
}

devices() {
  local t=${1:-} subjects keys kid tp s n=0 bound
  check_target "$t"
  check_names "$t"
  project_number >/dev/null
  load_provider "$t"
  subjects=$(bound_subjects "$t") || die "can't list who may impersonate $(invoker_sa "$t")"
  keys=$(list_keys "$TMP/$t.jwks") || die "the provider's key list doesn't pass the checks (reason above)"
  echo "Pool $(pool_id "$t"), provider $PROVIDER_ID: $(provider_summary)"
  if [[ -n "$PROV_STATE" && "$PROV_ISSUER" != "$(issuer_uri "$t")" ]]; then
    echo "WARNING: provider issuer is $PROV_ISSUER, expected $(issuer_uri "$t")"
  fi
  echo "Phones sign in as $(invoker_sa "$t")"
  echo
  printf '%-40s %-44s %s\n' KID "THUMBPRINT (RFC 7638)" "MAY IMPERSONATE"
  while IFS=$'\t' read -r kid tp; do
    [[ -n "$kid" ]] || continue
    n=$((n + 1))
    if grep -qxF -- "$kid" <<<"$subjects"; then bound=yes
    elif provider_usable; then bound="NO (orphan key: revoke or re-enrol it)"
    else bound="no (revoked)"; fi
    printf '%-40s %-44s %s\n' "$kid" "$tp" "$bound"
  done <<<"$keys"
  ((n > 0)) || echo "(no keys)"
  while IFS= read -r s; do
    [[ -n "$s" && "$s" != OTHER* ]] || continue
    cut -f1 <<<"$keys" | grep -xF -- "$s" >/dev/null \
      || echo "Orphan binding: $s has no key (infra/mode.sh revoke $t $s removes it)"
  done <<<"$subjects"
  grep '^OTHER ' <<<"$subjects" | sed 's/^OTHER /Also on the service account: /' || true
  echo
  if provider_usable; then
    echo "$n/$MAX_KEYS slots used"
  else
    echo "0/$MAX_KEYS usable: provider $(provider_summary)"
    ((n == 0)) || echo "(the keys above were revoked; the next enrol replaces them)"
  fi
}

adb_ready() {
  local addr=${1:-}
  command -v adb >/dev/null || return 1
  if [[ -n "$addr" ]]; then adb connect "$addr" >/dev/null || true; sleep 1; fi
  # ANDROID_SERIAL (adb's own variable) picks one phone when several are attached; every adb call below uses it.
  if [[ -n "${ANDROID_SERIAL:-}" ]]; then [[ $(adb get-state 2>/dev/null) == device ]]; return; fi
  [[ $(adb devices | awk 'NR>1 && $2=="device"' | wc -l) -eq 1 ]]
}

# fetch_enrol_file <file-target test|live|debug> <IP:PORT or ""> <out>: copies the app's enrol file off the phone,
# starting the app first if the file isn't there yet (the app writes it on start).
fetch_enrol_file() {
  local ft=$1 addr=$2 out=$3 pkg=$PKG path i
  [[ "$ft" == debug ]] && pkg=$PKG_DEBUG
  path="/sdcard/Android/data/$pkg/files/enrol/$ft.jwk.json"
  adb_ready "$addr" || die "phone not connected. Turn on Wireless debugging and pass its IP:PORT"
  adb shell pm path "$pkg" >/dev/null 2>&1 || die "$pkg is not installed on the phone"
  if ! adb shell test -s "$path" 2>/dev/null; then
    echo "Starting the app so it creates its key..."
    adb shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
    for i in $(seq 1 15); do
      adb shell test -s "$path" 2>/dev/null && break
      [[ $i -lt 15 ]] || die "the app didn't write $path (is it a build with phone keys?)"
      sleep 2
    done
  fi
  adb exec-out cat "$path" >"$out" || die "couldn't copy $path off the phone"
}

enrol() {
  local t=${1:-} addr="" debug=false file="" ft info kid model level appver tp subjects in_set=false bound=false
  local upload=true keys n_old n_new
  check_target "$t"
  shift
  while (($#)); do
    case $1 in
      --debug) debug=true ;;
      --jwk-file) [[ -n "${2:-}" ]] || die "--jwk-file needs a file"; file=$2; shift ;;
      --jwk-file=*) file=${1#*=} ;;
      -*) die "unknown option $1" ;;
      *) addr=$1 ;;
    esac
    shift
  done
  check_names "$t"
  lock_keys "$t"
  ft=$t
  if $debug; then
    [[ "$t" == test ]] || die "--debug keys are enrolled in the test pool only"
    ft=debug
  fi
  project_number >/dev/null

  if [[ -n "$file" ]]; then
    [[ -f "$file" ]] || die "no file $file"
    cp -- "$file" "$TMP/enrol.json" || die "can't read $file"
  else
    fetch_enrol_file "$ft" "$addr" "$TMP/enrol.json"
  fi
  info=$("${JWKS[@]}" enrol-file "$TMP/enrol.json" "$ft" "$TMP/new.jwk") || die "this key can't be enrolled (reason above)"
  IFS=$'\t' read -r kid model level appver tp <<<"$info"
  case $level in
    STRONGBOX | TEE) ;;
    *)
      [[ "$t" != live ]] || die "a $level key can't be enrolled for live (it must be in StrongBox or TEE)"
      echo "WARNING: $level key (not in secure hardware): for development-machine tests only"
      ;;
  esac

  [[ $(gc_read iam workload-identity-pools describe "$(pool_id "$t")" --location=global --project="$PROJECT" \
    --format='value(state)' || true) == ACTIVE ]] || die "pool $(pool_id "$t") isn't ACTIVE; run: infra/device-auth.sh setup $t"
  subjects=$(bound_subjects "$t") || die "can't list who may impersonate $(invoker_sa "$t")"
  grep -qxF -- "$kid" <<<"$subjects" && bound=true
  load_provider "$t"
  [[ -z "$PROV_STATE" || "$PROV_STATE" == ACTIVE ]] || die "provider $PROVIDER_ID is $PROV_STATE; expected ACTIVE"

  # A disabled provider holds only revoked keys (revoke disables it instead of uploading an empty set), so it is
  # re-enabled with the new key alone.
  if provider_usable; then cp "$TMP/$t.jwks" "$TMP/base.jwks"; else : >"$TMP/base.jwks"; fi
  keys=$(list_keys "$TMP/base.jwks") || die "the provider's key list doesn't pass the checks (reason above); nothing changed"
  if grep -qxF -- "$kid"$'\t'"$tp" <<<"$keys"; then
    in_set=true
    cp "$TMP/base.jwks" "$TMP/new.jwks"
  else
    "${JWKS[@]}" add "$TMP/base.jwks" "$TMP/new.jwk" >"$TMP/new.jwks" || die "not enrolled (reason above)"
  fi
  if $in_set && $bound; then
    echo "$kid is already enrolled for $t; nothing to do."
    return 0
  fi
  $in_set && upload=false
  n_old=$(count_keys "$TMP/base.jwks") || die "can't count the keys of $t"
  n_new=$(count_keys "$TMP/new.jwks") || die "can't count the new keys of $t"

  echo "Phone:        $model, app $appver"
  echo "Key:          $kid ($level), thumbprint $tp"
  echo "Enrol in:     $t (pool $(pool_id "$t")); it may then act as $(invoker_sa "$t")"
  if $upload; then
    echo "Key list:     $n_old -> $n_new of $MAX_KEYS"
    "${JWKS[@]}" diff "$TMP/$t.jwks" "$TMP/new.jwks" | sed 's/^/              /' || die "can't compare the key lists"
    [[ -n "$PROV_STATE" ]] || echo "              (creates provider $PROVIDER_ID)"
    [[ "$PROV_DISABLED" != true ]] || echo "              (re-enables provider $PROVIDER_ID; its old keys were revoked)"
  else
    echo "Key list:     key already there; only its binding is missing"
  fi
  confirm "$t" "enrol live" "Enrol this phone?" || die "not confirmed; nothing changed"

  if $upload; then
    if [[ -z "$PROV_STATE" ]]; then
      gcloud iam workload-identity-pools providers create-oidc "$PROVIDER_ID" --workload-identity-pool="$(pool_id "$t")" \
        --location=global --project="$PROJECT" --issuer-uri="$(issuer_uri "$t")" \
        --attribute-mapping=google.subject=assertion.sub --jwk-json-path="$TMP/new.jwks" \
        --display-name="Own Terminal $t phone keys" --description="Uploaded phone public keys (infra/mode.sh enrol)" \
        --quiet >/dev/null || die "couldn't create provider $PROVIDER_ID; check: infra/mode.sh devices $t"
    else
      gcloud iam workload-identity-pools providers update-oidc "$PROVIDER_ID" --workload-identity-pool="$(pool_id "$t")" \
        --location=global --project="$PROJECT" --jwk-json-path="$TMP/new.jwks" --no-disabled --quiet >/dev/null \
        || die "couldn't upload the key list; check: infra/mode.sh devices $t"
    fi
    wait_for_provider "$t" enabled \
      || die "uploaded the keys but the provider reads back differently; check: infra/mode.sh devices $t"
  fi
  if ! $bound; then
    gcloud iam service-accounts add-iam-policy-binding "$(invoker_sa "$t")" --project="$PROJECT" \
      --role="$WIF_ROLE" --member="$(principal_for "$t" "$kid")" --quiet >/dev/null \
      || die "the key is uploaded but its binding couldn't be added; run the same enrol again to finish"
  fi
  echo "Enrolled $kid for $t ($n_new/$MAX_KEYS). Ready in about 90 seconds."
  is_open_to_phones "$t" || echo "Note: $(service_name "$t") isn't open to phones; run: infra/mode.sh open $t"
}

is_open_to_phones() {
  local members
  members=$(svc_policy "$1" | invoker_members) || die "can't read the IAM policy of $(service_name "$1")"
  has_member "$members" "serviceAccount:$(invoker_sa "$1")"
}

revoke() {
  local t=${1:-} kid=${2:-} subjects in_set=false bound=false left keys
  check_target "$t"
  [[ -n "$kid" ]] || die "usage: infra/mode.sh revoke $t KID (see: infra/mode.sh devices $t)"
  check_names "$t"
  lock_keys "$t"
  project_number >/dev/null
  load_provider "$t"
  subjects=$(bound_subjects "$t") || die "can't list who may impersonate $(invoker_sa "$t")"
  grep -qxF -- "$kid" <<<"$subjects" && bound=true
  keys=$(list_keys "$TMP/$t.jwks") || die "the provider's key list doesn't pass the checks (reason above); nothing changed"
  if provider_usable && cut -f1 <<<"$keys" | grep -xF -- "$kid" >/dev/null; then in_set=true; fi
  $in_set || $bound || die "$kid is not enrolled for $t (see: infra/mode.sh devices $t)"

  if $in_set; then
    "${JWKS[@]}" remove "$TMP/$t.jwks" "$kid" >"$TMP/new.jwks" || die "not revoked (reason above)"
    left=$(count_keys "$TMP/new.jwks") || die "can't count the remaining keys"
    echo "Removes key $kid from $t ($left of $MAX_KEYS left)$($bound && echo ' and its binding')."
    ((left > 0)) || echo "It is the last key, so provider $PROVIDER_ID is disabled instead (no phone can sign in)."
  else
    echo "Key $kid is already gone; removes its leftover binding."
  fi
  confirm "$t" "revoke live" "Revoke $kid?" || die "not confirmed; nothing changed"

  if $in_set; then
    if ((left > 0)); then
      gcloud iam workload-identity-pools providers update-oidc "$PROVIDER_ID" --workload-identity-pool="$(pool_id "$t")" \
        --location=global --project="$PROJECT" --jwk-json-path="$TMP/new.jwks" --quiet >/dev/null \
        || die "couldn't upload the key list; nothing else changed (check: infra/mode.sh devices $t)"
    else
      gcloud iam workload-identity-pools providers update-oidc "$PROVIDER_ID" --workload-identity-pool="$(pool_id "$t")" \
        --location=global --project="$PROJECT" --disabled --quiet >/dev/null \
        || die "couldn't disable provider $PROVIDER_ID; nothing else changed (check: infra/mode.sh devices $t)"
    fi
    wait_for_provider "$t" "$( ((left > 0)) && echo enabled || echo disabled)" \
      || echo "WARNING: the provider still reads back unchanged; check soon with: infra/mode.sh devices $t"
  fi
  if $bound; then
    gcloud iam service-accounts remove-iam-policy-binding "$(invoker_sa "$t")" --project="$PROJECT" \
      --role="$WIF_ROLE" --member="$(principal_for "$t" "$kid")" --quiet >/dev/null \
      || die "couldn't remove the binding of $kid; run the same revoke again to finish"
  fi
  echo "Revoked $kid: it can't get new tokens from now on."
  echo "A token it already has keeps working for up to 1 hour. To stop every phone now: infra/mode.sh close $t"
}

installed_version() {
  adb shell dumpsys package "$PKG" 2>/dev/null | sed -n 's/^ *versionName=//p' | head -1
}

apk_version() {
  local sdk bt
  sdk=$(sed -n 's/^sdk\.dir=//p' "$ROOT/android/local.properties" | tail -1)
  bt=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
  "$bt/aapt2" dump badging "$APK" 2>/dev/null | sed -n "s/.*versionName='\([^']*\)'.*/\1/p"
}

install_apk() {
  check_target "$1"
  [[ -f "$APK" ]] || die "no release APK; build it with android/release.sh $1"
  local v; v=$(apk_version)
  [[ "$v" == *"-$1" ]] || die "the built APK is $v, not a $1 build. Run: android/release.sh $1"
  adb_ready "${2:-}" || die "phone not connected. Turn on Wireless debugging and pass its IP:PORT"
  adb install -r "$APK" | tail -1 || die "install failed"
  echo "Phone now has: $(installed_version)"
}

# After an install: offers to enrol the phone if its <t> key isn't one of the <t> provider's usable keys.
check_phone_enrolled() {
  local t=$1 info kid tp keys subjects
  project_number >/dev/null
  fetch_enrol_file "$t" "" "$TMP/phone.json"
  info=$("${JWKS[@]}" enrol-file "$TMP/phone.json" "$t" "$TMP/phone.jwk") \
    || die "the phone's key file doesn't pass the checks (reason above)"
  IFS=$'\t' read -r kid _ _ _ tp <<<"$info"
  load_provider "$t"
  keys=$(list_keys "$TMP/$t.jwks") || die "the provider's key list doesn't pass the checks (reason above)"
  subjects=$(bound_subjects "$t") || die "can't list who may impersonate $(invoker_sa "$t")"
  if provider_usable && grep -qxF -- "$kid"$'\t'"$tp" <<<"$keys" && grep -qxF -- "$kid" <<<"$subjects"; then
    echo "Phone key $kid is enrolled for $t."
    return 0
  fi
  echo "This phone's $t key ($kid) isn't enrolled, so the app can't reach the $t backend."
  if confirm test "" "Enrol it now?"; then enrol "$t" --jwk-file "$TMP/phone.json"; else echo "Not enrolled."; fi
}

status() {
  local no_phone=false t svc info url iam members state n fired
  [[ "${1:-}" == --no-phone ]] && no_phone=true
  [[ -z "${1:-}" || $no_phone == true ]] || die "unknown option $1"
  check_names test
  check_names live
  project_number >/dev/null
  for t in test live; do
    svc=$(service_name "$t")
    info=$(svc_info "$t") || die "can't read $svc"
    read -r url iam <<<"$info"
    members=$(svc_policy "$t" | invoker_members) || die "can't read the IAM policy of $svc"
    load_provider "$t"
    n=$(usable_keys "$t") || die "can't count the keys of $t"
    if [[ "$iam" == off ]]; then state="PUBLIC (invoker IAM check off)"
    elif is_public "$members"; then state=PUBLIC
    elif has_member "$members" "serviceAccount:$(invoker_sa "$t")"; then state="OPEN (phones: $n/$MAX_KEYS)"
    elif [[ -n "$members" ]]; then state="OPEN (to other members only)"
    else state=CLOSED; fi
    printf '%-22s %-30s IAM check %-3s %s\n' "$svc" "$state" "$iam" "$url"
    if [[ "$state" == PUBLIC* ]] && has_member "$members" "serviceAccount:$(invoker_sa "$t")"; then
      printf '%-22s %s\n' "" "also open to phones ($n/$MAX_KEYS)"
    fi
    awk -v sa="serviceAccount:$(invoker_sa "$t")" 'NF == 2 && $2 != sa &&$2 != "allUsers" && $2 != "allAuthenticatedUsers" {
      printf "%-22s other invoker: %s (%s)\n", "", $2, $1 }' <<<"$members"
  done
  fired=$(gcloud logging read 'resource.labels.service_name="budget-killswitch" AND textPayload:"KILL SWITCH"' \
    --project="$PROJECT" --freshness=31d --limit=1 --format='value(timestamp)' 2>/dev/null || true)
  [[ -n "$fired" ]] && echo "Budget kill switch last fired: $fired (last 31 days; if that wasn't a test, see docs/deploy.md)"
  if $no_phone; then :
  elif adb_ready ""; then echo "Phone app: $(installed_version)"
  else echo "Phone app: (phone not connected)"; fi
  [[ -f "$APK" ]] && echo "Built APK: $(apk_version)"
  return 0
}

main() {
  local cmd=${1:-status} target addr keep a
  shift || true
  case "$cmd" in
    status) status "$@" ;;
    open) open_svc "${1:-}" "${2:-}" ;;
    close) close_svc "${1:-}" ;;
    devices) devices "${1:-}" ;;
    enrol) enrol "$@" ;;
    revoke) revoke "${1:-}" "${2:-}" ;;
    install) install_apk "${1:-}" "${2:-}" ;;
    switch)
      target=${1:-}; check_target "$target"; shift
      addr=""; keep=false
      for a in "$@"; do [[ "$a" == --keep-other ]] && keep=true || addr=$a; done
      [[ "$target" == live ]] && echo "*** Switching to LIVE: the phone will take REAL MONEY. ***"
      "$ROOT/android/release.sh" "$target"
      open_svc "$target"
      install_apk "$target" "$addr"
      check_phone_enrolled "$target"
      $keep || close_svc "$(other "$target")" || echo "(left $(service_name "$(other "$target")") open)"
      status
      ;;
    -h | --help | help) usage ;;
    *) usage; exit 2 ;;
  esac
}

# Sourced (infra/test_scripts.sh does, to call single functions against a stub gcloud): define the functions only.
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then main "$@"; fi
