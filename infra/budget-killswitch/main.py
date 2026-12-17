"""Budget kill switch for the ownterminal Cloud Run services.

Triggered by Cloud Billing budget notifications on Pub/Sub. When the budget's actual cost
reaches its amount (costAmount >= budgetAmount * KILL_AT_FRACTION), it removes every invoker
binding (`roles/run.invoker` and `roles/run.servicesInvoker`, whatever the member: `allUsers`,
invoker service accounts, users) from every Cloud Run service in REGION whose name starts with
SERVICE_PREFIX. Google rejects those requests at the IAM layer, and requests denied by IAM are
not billed, so the cost stops. Nothing is deleted. For each service it logs the role and members
it removed ("KILL SWITCH: <service>: removed ..."), so they can be re-added (see docs/deploy.md).

Test hook: a message with an "onlyService" field locks only the service it names (it must start
with SERVICE_PREFIX and match an existing service exactly), whatever its budgetDisplayName, so a
mistyped "TEST" can't widen it. Real budget notifications never carry the field. It can only
narrow what is locked: a bad or unknown onlyService locks nothing, and so does a message with
budgetDisplayName "TEST" but no onlyService.

Notification format: https://cloud.google.com/billing/docs/how-to/budgets-programmatic-notifications
"""

import base64
import json
import logging
import os

import functions_framework
import google.auth
from google.auth.transport.requests import AuthorizedSession

logging.basicConfig(level=logging.INFO)
log = logging.getLogger("killswitch")

RUN_API = "https://run.googleapis.com/v2"
INVOKER_ROLES = {"roles/run.invoker", "roles/run.servicesInvoker"}
POLICY_VERSION = 3
TEST_BUDGET_NAME = "TEST"


def should_kill(data: dict, fraction: float) -> bool:
    """True when actual (not forecast) cost has reached the budget."""
    try:
        cost = float(data["costAmount"])
        budget = float(data["budgetAmount"])
    except (KeyError, TypeError, ValueError):
        return False
    return budget > 0 and cost >= budget * fraction


def strip_invokers(policy: dict) -> list[dict]:
    """Removes every invoker binding (any member, with or without a condition) in place.

    Sets the policy version to 3 so a policy with conditional bindings can be written back.
    Returns the removed invoker bindings (empty, i.e. falsy, if there were none).
    """
    bindings = policy.get("bindings", [])
    kept = [b for b in bindings if b.get("role") not in INVOKER_ROLES and b.get("members")]
    removed = [b for b in bindings if b.get("role") in INVOKER_ROLES]
    policy["bindings"] = kept
    policy["version"] = POLICY_VERSION
    return removed


def describe_bindings(bindings: list[dict]) -> str:
    """'roles/run.invoker: allUsers, serviceAccount:x; ...' (conditions by title), for the log."""
    parts = []
    for b in bindings:
        cond = b.get("condition")
        role = b.get("role", "?") + (f" (if {cond.get('title') or cond.get('expression')!r})" if cond else "")
        parts.append(f"{role}: {', '.join(b.get('members') or []) or '(no members)'}")
    return "; ".join(parts)


def short_name(service: dict) -> str:
    return service["name"].rsplit("/", 1)[-1]  # projects/.../locations/.../services/<id>


def list_services(session, project: str, region: str) -> list[dict]:
    url = f"{RUN_API}/projects/{project}/locations/{region}/services"
    services, token = [], None
    while True:
        resp = session.get(url, params={"pageToken": token} if token else None)
        resp.raise_for_status()
        body = resp.json()
        services.extend(body.get("services", []))
        token = body.get("nextPageToken")
        if not token:
            return services


def select_targets(services: list[dict], prefix: str, data: dict) -> list[dict] | None:
    """Services to lock, or None to lock nothing.

    A message with onlyService (whatever its budgetDisplayName) only ever locks the one service it
    names, or nothing if that name is bad. A TEST message without onlyService locks nothing. Any
    other message (a real budget notification) locks every service whose name starts with the prefix.
    """
    in_scope = [s for s in services if short_name(s).startswith(prefix)]
    if "onlyService" in data:
        only = data["onlyService"]
        if not isinstance(only, str) or not only.startswith(prefix):
            log.error("onlyService %r is not a %s* service; locking nothing", only, prefix)
            return None
        match = [s for s in in_scope if short_name(s) == only]
        if not match:
            log.error("onlyService %r does not exist; locking nothing", only)
            return None
        return match
    if data.get("budgetDisplayName") == TEST_BUDGET_NAME:
        log.error("TEST message without onlyService; locking nothing")
        return None
    return in_scope


def lock_service(session, service: dict) -> bool:
    """Strips the service's invokers. Returns True if its IAM policy was changed."""
    name = service["name"]
    if service.get("invokerIamDisabled"):
        log.error("KILL SWITCH: %s is public with IAM check off; cannot lock by IAM", short_name(service))
    pol = session.get(f"{RUN_API}/{name}:getIamPolicy", params={"options.requestedPolicyVersion": POLICY_VERSION})
    pol.raise_for_status()
    policy = pol.json()
    removed = strip_invokers(policy)
    if not removed:
        return False
    r = session.post(f"{RUN_API}/{name}:setIamPolicy", json={"policy": policy})
    r.raise_for_status()
    # What to re-add when restoring access (docs/deploy.md). Members are service accounts, users or allUsers.
    log.warning("KILL SWITCH: %s: removed %s", short_name(service), describe_bindings(removed))
    return True


def lock_services(session, project: str, region: str, prefix: str, data: dict) -> list[str]:
    targets = select_targets(list_services(session, project, region), prefix, data)
    if targets is None:
        return []
    locked, failed = [], []
    for svc in targets:
        try:
            if lock_service(session, svc):
                locked.append(short_name(svc))
        except Exception:  # keep going: one failure must not leave the other services open
            log.exception("KILL SWITCH: failed to lock %s", short_name(svc))
            failed.append(short_name(svc))
    if failed:
        raise RuntimeError(f"KILL SWITCH: could not lock {failed} (locked {locked})")
    return locked


@functions_framework.cloud_event
def on_budget(cloud_event):
    msg = cloud_event.data.get("message", {})
    try:
        data = json.loads(base64.b64decode(msg.get("data", "")).decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        log.error("Unreadable budget notification; ignoring")
        return
    if not isinstance(data, dict):
        log.error("Budget notification is not a JSON object; ignoring")
        return
    fraction = float(os.environ.get("KILL_AT_FRACTION", "1.0"))
    log.info(
        "Budget %s: cost %s / %s %s%s",
        data.get("budgetDisplayName"), data.get("costAmount"), data.get("budgetAmount"), data.get("currencyCode"),
        f" (onlyService {data['onlyService']!r})" if "onlyService" in data else "",
    )
    if not should_kill(data, fraction):
        return
    creds, _ = google.auth.default(scopes=["https://www.googleapis.com/auth/cloud-platform"])
    locked = lock_services(
        AuthorizedSession(creds),
        os.environ["TARGET_PROJECT"],
        os.environ.get("TARGET_REGION", "europe-west2"),
        os.environ.get("SERVICE_PREFIX", "ownterminal-backend-"),
        data,
    )
    if locked:
        log.warning("KILL SWITCH: removed all invoker access from %s", locked)
    else:
        log.info("Budget reached; no invoker bindings to remove")
