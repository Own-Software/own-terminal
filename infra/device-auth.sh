#!/usr/bin/env bash
# Phone-key access (Workload Identity Federation): the per-target resources that don't depend on any phone.
#
#   infra/device-auth.sh setup test|live   create the target's device pool and invoker service account if they
#                                          don't exist; re-running changes nothing. Live asks to confirm first.
#
# Names come from infra/ownterminal.conf (see ownterminal.conf.example). setup does NOT create the provider (it needs the
# first phone key; infra/mode.sh enrol does that), gives the service account no roles and no keys, and does NOT
# touch any Cloud Run IAM (that is infra/mode.sh open/close).
set -euo pipefail
. "$(dirname "$0")/lib.sh"

REQUIRED_APIS=(iam.googleapis.com sts.googleapis.com iamcredentials.googleapis.com)

check_apis() {
  local enabled api ans missing=()
  enabled=$(gcloud services list --enabled --project="$PROJECT" --format='value(config.name)')
  for api in "${REQUIRED_APIS[@]}"; do grep -qx "$api" <<<"$enabled" || missing+=("$api"); done
  if ((${#missing[@]} == 0)); then
    echo "APIs        ${REQUIRED_APIS[*]}: enabled"
    return
  fi
  read -r -p "Not enabled in $PROJECT: ${missing[*]}. Enable them now? [y/N] " ans || ans=""
  [[ "$ans" == [yY] ]] || die "these APIs are needed; nothing changed"
  gcloud services enable "${missing[@]}" --project="$PROJECT"
  echo "APIs        enabled ${missing[*]}"
}

# Prints "<state> <disabled>" for the pool, or nothing if it doesn't exist.
pool_state() {
  local out rc
  out=$(gc_read iam workload-identity-pools describe "$1" --location=global --project="$PROJECT" \
    --format='value(state,disabled)') || { rc=$?; [[ $rc -eq 3 ]] || exit "$rc"; out=""; }
  echo "$out"
}

setup_pool() {
  local t=$1 pool state st dis i
  pool=$(pool_id "$t")
  state=$(pool_state "$pool")
  read -r st dis <<<"$state" || true
  case "${st:-}" in
    "")
      gcloud iam workload-identity-pools create "$pool" --location=global --project="$PROJECT" \
        --display-name="Own Terminal $t phones" \
        --description="Phone keys allowed to call $(service_name "$t") (via $(invoker_sa_id "$t"))" --quiet
      for i in 1 2 3 4 5 6; do  # a new pool can read as NOT_FOUND for a few seconds
        state=$(pool_state "$pool")
        read -r st dis <<<"$state" || true
        [[ -z "${st:-}" && $i -lt 6 ]] || break
        sleep 5
      done
      [[ "${st:-}" == ACTIVE ]] || die "created pool $pool but it shows state '${st:-none}'"
      echo "pool        $pool: created (ACTIVE)"
      ;;
    ACTIVE)
      echo "pool        $pool: exists (ACTIVE)"
      ;;
    DELETED)
      die "pool $pool is DELETED (soft-deleted; its name stays reserved for 30 days). Either undelete it:
  gcloud iam workload-identity-pools undelete $pool --location=global --project=$PROJECT
or set a new POOL_ID_PATTERN in ownterminal.conf. Nothing changed."
      ;;
    *)
      die "pool $pool is in state '$st'; expected ACTIVE. Nothing changed."
      ;;
  esac
  [[ "${dis:-}" != True ]] || echo "            WARNING: pool $pool is DISABLED (no phone can sign in until it is enabled)"
}

setup_invoker_sa() {
  local t=$1 email disabled rc i keys roles bindings
  email=$(invoker_sa "$t")
  if disabled=$(gc_read iam service-accounts describe "$email" --project="$PROJECT" --format='value(disabled)'); then
    echo "invoker SA  $email: exists"
  else
    rc=$?; [[ $rc -eq 3 ]] || exit "$rc"
    gcloud iam service-accounts create "$(invoker_sa_id "$t")" --project="$PROJECT" \
      --display-name="Own Terminal $t phones: invoke only" \
      --description="Impersonated by enrolled phones (pool $(pool_id "$t")). Only role: run.invoker on $(service_name "$t"), added by mode.sh open." \
      --quiet
    for i in 1 2 3 4 5 6; do  # a new service account can take a few seconds to become readable
      if disabled=$(gc_read iam service-accounts describe "$email" --project="$PROJECT" --format='value(disabled)' 2>/dev/null); then
        break
      fi
      [[ $i -lt 6 ]] || die "created $email but can't read it back"
      sleep 5
    done
    echo "invoker SA  $email: created"
  fi
  [[ "$disabled" != True ]] || echo "            WARNING: $email is DISABLED"

  keys=$(gcloud iam service-accounts keys list --iam-account="$email" --project="$PROJECT" --managed-by=user \
    --format='value(name.basename())')
  roles=$(gcloud projects get-iam-policy "$PROJECT" --flatten='bindings[].members' \
    --filter="bindings.members=serviceAccount:$email" --format='value(bindings.role)')
  bindings=$(gcloud iam service-accounts get-iam-policy "$email" --project="$PROJECT" --flatten='bindings[].members' \
    --format='value(bindings.role,bindings.members)' | tr '\t' ' ' | sed '/^ *$/d')
  echo "            project roles: ${roles:-none}"
  echo "            user-managed keys: ${keys:-none}"
  echo "            who may impersonate it: ${bindings:-nobody yet (mode.sh enrol adds each phone)}"
  [[ -z "$roles" ]] || echo "            WARNING: it should have no project roles; remove them"
  [[ -z "$keys" ]] || echo "            WARNING: it should have no keys; delete them"
}

show_provider() {
  local t=$1 pool out rc
  pool=$(pool_id "$t")
  out=$(gc_read iam workload-identity-pools providers describe "$PROVIDER_ID" --workload-identity-pool="$pool" \
    --location=global --project="$PROJECT" --format='value(state,disabled)') \
    || { rc=$?; [[ $rc -eq 3 ]] || exit "$rc"; out=""; }
  if [[ -z "$out" ]]; then
    echo "provider    $PROVIDER_ID: not created (infra/mode.sh enrol $t creates it with the first phone key)"
  else
    echo "provider    $PROVIDER_ID: exists ($(tr '\t' ' ' <<<"$out"))"
  fi
}

setup() {
  local t=${1:-} ans
  check_target "$t"
  check_names "$t"
  if [[ "$t" == live ]]; then
    read -r -p "This creates the LIVE phone pool and invoker service account in $PROJECT. Type 'setup live': " ans \
      || ans=""
    [[ "$ans" == "setup live" ]] || die "not confirmed; nothing changed"
  fi
  project_number >/dev/null
  echo "Project     $PROJECT (number $PROJECT_NUMBER), target $t"
  check_apis
  setup_pool "$t"
  setup_invoker_sa "$t"
  show_provider "$t"
  echo "Cloud Run   $(service_name "$t"): IAM not touched (infra/mode.sh open/close)"
}

case "${1:-}" in
  setup) setup "${2:-}" ;;
  *) sed -n '2,9p' "$0"; exit 2 ;;
esac
