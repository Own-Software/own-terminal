# Shared helpers for the infra scripts. Source it; don't run it:  . "$(dirname "$0")/lib.sh"
#
# Reads infra/ownterminal.conf (or $OWN_TERMINAL_CONF) as plain KEY=value lines (never executed as shell code) and derives
# every project-specific name from it. Nothing project-specific is written in the scripts themselves.

INFRA_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
CONF_KEYS=(PROJECT REGION SERVICE_PREFIX POOL_ID_PATTERN PROVIDER_ID ISSUER_PATTERN INVOKER_SA_PATTERN)

die() { echo "Error: $*" >&2; exit 1; }

load_conf() {
  local file=${OWN_TERMINAL_CONF:-$INFRA_DIR/ownterminal.conf} line key val n=0
  [[ -f "$file" ]] || die "no $file; copy infra/ownterminal.conf.example to it and fill it in"
  for key in "${CONF_KEYS[@]}"; do unset "$key"; done
  while IFS= read -r line || [[ -n "$line" ]]; do
    n=$((n + 1))
    line=${line%$'\r'}
    [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
    [[ "$line" =~ ^([A-Z_]+)=(.*)$ ]] || die "$file line $n: expected KEY=value"
    key=${BASH_REMATCH[1]} val=${BASH_REMATCH[2]}
    [[ " ${CONF_KEYS[*]} " == *" $key "* ]] || die "$file line $n: unknown setting $key"
    if [[ "$val" =~ ^\"(.*)\"$ || "$val" =~ ^\'(.*)\'$ ]]; then val=${BASH_REMATCH[1]}; fi
    printf -v "$key" '%s' "$val"
  done <"$file"
  for key in "${CONF_KEYS[@]}"; do
    [[ -n "${!key:-}" ]] || die "$file: $key is not set"
  done
  local pat
  for pat in POOL_ID_PATTERN ISSUER_PATTERN INVOKER_SA_PATTERN; do
    [[ "${!pat}" == *"{target}"* ]] || die "$file: $pat must contain {target}, so test and live never share it"
  done
  [[ "$ISSUER_PATTERN" == https://* ]] || die "$file: ISSUER_PATTERN must start with https://"
}

check_target() { [[ "${1:-}" == test || "${1:-}" == live ]] || die "target must be 'test' or 'live'"; }

_fill() { local pat=$1; printf '%s\n' "${pat//\{target\}/$2}"; }

service_name()  { echo "${SERVICE_PREFIX}$1"; }
pool_id()       { _fill "$POOL_ID_PATTERN" "$1"; }
issuer_uri()    { _fill "$ISSUER_PATTERN" "$1"; }
invoker_sa_id() { _fill "$INVOKER_SA_PATTERN" "$1"; }
invoker_sa()    { echo "$(invoker_sa_id "$1")@${PROJECT}.iam.gserviceaccount.com"; }

# Checks the settings and the IDs derived from them against Google's naming rules before any API call (they end up in
# gcloud arguments, resource paths and a lock file name).
check_names() {
  local p s
  [[ "$PROJECT" =~ ^[a-z][a-z0-9-]{4,28}[a-z0-9]$ ]] \
    || die "PROJECT '$PROJECT' must be a project ID: 6-30 of [a-z0-9-], starting with a letter, not ending with -"
  [[ "$REGION" =~ ^[a-z]+-[a-z]+[0-9]+$ ]] || die "REGION '$REGION' must be a region such as europe-west2"
  # Cloud Run names: at most 49 of [a-z0-9-], starting with a letter; the prefix leaves room for "test"/"live".
  [[ "$SERVICE_PREFIX" =~ ^[a-z][a-z0-9-]{0,44}$ ]] \
    || die "SERVICE_PREFIX '$SERVICE_PREFIX' must be 1-45 of [a-z0-9-], starting with a letter"
  p=$(pool_id "$1") s=$(invoker_sa_id "$1")
  [[ "$p" =~ ^[a-z0-9-]{4,32}$ && "$p" != gcp-* ]] || die "pool id '$p' must be 4-32 of [a-z0-9-], not starting gcp-"
  [[ "$PROVIDER_ID" =~ ^[a-z0-9-]{4,32}$ && "$PROVIDER_ID" != gcp-* ]] || die "provider id '$PROVIDER_ID' is invalid"
  [[ "$s" =~ ^[a-z][a-z0-9-]{4,28}[a-z0-9]$ ]] || die "service account id '$s' must be 6-30 of [a-z0-9-]"
}

PROJECT_NUMBER=""
project_number() {
  if [[ -z "$PROJECT_NUMBER" ]]; then
    PROJECT_NUMBER=$(gcloud projects describe "$PROJECT" --format='value(projectNumber)') \
      || die "can't read project $PROJECT"
    [[ "$PROJECT_NUMBER" =~ ^[0-9]+$ ]] || die "unexpected project number '$PROJECT_NUMBER'"
  fi
  echo "$PROJECT_NUMBER"
}

# Full resource names, as used in STS audiences and principal:// members. Call project_number once in the
# main shell first, so these $(...) calls reuse it.
pool_resource()     { echo "projects/$(project_number)/locations/global/workloadIdentityPools/$(pool_id "$1")"; }
provider_audience() { echo "//iam.googleapis.com/$(pool_resource "$1")/providers/${PROVIDER_ID}"; }
principal_for()     { echo "principal://iam.googleapis.com/$(pool_resource "$1")/subject/$2"; }

# Runs a gcloud read command (describe/list). Prints its output and returns 0; returns 3 if the thing doesn't
# exist (NOT_FOUND); any other failure prints gcloud's error and exits.
#   out=$(gc_read iam ... describe X) || { rc=$?; [[ $rc -eq 3 ]] || exit "$rc"; out=""; }
gc_read() {
  local err out
  err=$(mktemp) || die "mktemp failed"
  if out=$(gcloud "$@" 2>"$err"); then
    rm -f "$err"
    printf '%s\n' "$out"
    return 0
  fi
  if grep -q 'NOT_FOUND' "$err"; then
    rm -f "$err"
    return 3
  fi
  cat "$err" >&2
  rm -f "$err"
  die "gcloud $1 $2 $3 failed"
}

load_conf
