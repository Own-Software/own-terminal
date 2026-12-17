import copy
import logging
import sys
import types
import unittest

# The logic under test is pure; stub the cloud libraries so the tests run without installing them.
for _name in ("functions_framework", "google", "google.auth", "google.auth.transport", "google.auth.transport.requests"):
    sys.modules.setdefault(_name, types.ModuleType(_name))
sys.modules["functions_framework"].cloud_event = lambda f: f
sys.modules["google.auth.transport.requests"].AuthorizedSession = object

from main import RUN_API, lock_services, should_kill, strip_invokers  # noqa: E402

# main's basicConfig prints every log line; the tests check them with assertLogs instead.
logging.getLogger().handlers[:] = [logging.NullHandler()]

PREFIX = "ownterminal-backend-"
PARENT = "projects/p/locations/r"
SA = "serviceAccount:ownterminal-test-invoker@p.iam.gserviceaccount.com"


class ShouldKillTest(unittest.TestCase):
    def test_below_budget(self):
        self.assertFalse(should_kill({"costAmount": 0.99, "budgetAmount": 1.0}, 1.0))

    def test_at_budget(self):
        self.assertTrue(should_kill({"costAmount": 1.0, "budgetAmount": 1.0}, 1.0))

    def test_forecast_only_is_ignored(self):
        self.assertFalse(should_kill({"costAmount": 0.1, "budgetAmount": 1.0, "forecastThresholdExceeded": 5}, 1.0))

    def test_malformed(self):
        self.assertFalse(should_kill({}, 1.0))
        self.assertFalse(should_kill({"costAmount": "x", "budgetAmount": 1}, 1.0))
        self.assertFalse(should_kill({"costAmount": 5, "budgetAmount": 0}, 1.0))


class StripInvokersTest(unittest.TestCase):
    def test_strips_public_and_service_account_members(self):
        policy = {"bindings": [{"role": "roles/run.invoker", "members": ["allUsers", SA, "user:a@example.com"]},
                               {"role": "roles/run.servicesInvoker", "members": ["allAuthenticatedUsers", SA]}],
                  "etag": "x"}
        self.assertTrue(strip_invokers(policy))
        self.assertEqual(policy["bindings"], [])
        self.assertEqual(policy["etag"], "x")

    def test_leaves_other_roles(self):
        admin = {"role": "roles/run.admin", "members": ["user:a@example.com"]}
        viewer = {"role": "roles/run.viewer", "members": [SA]}
        policy = {"bindings": [{"role": "roles/run.invoker", "members": [SA]}, admin, viewer]}
        self.assertTrue(strip_invokers(policy))
        self.assertEqual(policy["bindings"], [admin, viewer])

    def test_strips_conditional_invoker_binding(self):
        policy = {"version": 3, "bindings": [
            {"role": "roles/run.invoker", "members": [SA], "condition": {"title": "t", "expression": "true"}}]}
        self.assertTrue(strip_invokers(policy))
        self.assertEqual(policy["bindings"], [])

    def test_removes_empty_bindings(self):
        policy = {"bindings": [{"role": "roles/run.admin", "members": []},
                               {"role": "roles/run.viewer"},
                               {"role": "roles/run.invoker", "members": []}]}
        self.assertTrue(strip_invokers(policy))
        self.assertEqual(policy["bindings"], [])

    def test_already_closed(self):
        policy = {"version": 1, "etag": "e"}
        self.assertFalse(strip_invokers(policy))
        policy = {"bindings": [{"role": "roles/run.admin", "members": ["user:a@example.com"]}]}
        self.assertFalse(strip_invokers(policy))

    def test_sets_version_3(self):
        policy = {"version": 1, "bindings": [{"role": "roles/run.invoker", "members": ["allUsers"]}]}
        strip_invokers(policy)
        self.assertEqual(policy["version"], 3)


class HTTPError(Exception):
    """Stands in for requests.HTTPError."""


class FakeResponse:
    def __init__(self, body, status=200):
        self.body = body
        self.status = status

    def raise_for_status(self):
        if self.status >= 400:
            raise HTTPError(f"{self.status} error")

    def json(self):
        return copy.deepcopy(self.body)


class FakeSession:
    """Fake Cloud Run v2 API: a service list and one IAM policy per service."""

    def __init__(self, services, policies, page_size=None, status=None):
        self.services = services
        self.policies = policies
        self.page_size = page_size or max(len(services), 1)
        self.status = status or {}  # "list", "get:<service>" or "set:<service>" -> HTTP status
        self.gets = []
        self.sets = {}

    def get(self, url, params=None):
        self.gets.append((url, params))
        if url == f"{RUN_API}/{PARENT}/services":
            start = int((params or {}).get("pageToken", 0))
            end = start + self.page_size
            body = {"services": self.services[start:end]}
            if end < len(self.services):
                body["nextPageToken"] = str(end)
            return FakeResponse(body, self.status.get("list", 200))
        name = url.removeprefix(f"{RUN_API}/").removesuffix(":getIamPolicy")
        return FakeResponse(self.policies[name], self.status.get("get:" + name.rsplit("/", 1)[-1], 200))

    def post(self, url, json):
        name = url.removeprefix(f"{RUN_API}/").removesuffix(":setIamPolicy")
        status = self.status.get("set:" + name.rsplit("/", 1)[-1], 200)
        if status < 400:
            self.sets[name.rsplit("/", 1)[-1]] = json["policy"]
        return FakeResponse(json["policy"], status)


def svc(short, **extra):
    return {"name": f"{PARENT}/services/{short}", **extra}


def open_policy():
    return {"version": 1, "etag": "e", "bindings": [{"role": "roles/run.invoker", "members": ["allUsers", SA]}]}


def session(*services):
    return FakeSession([svc("budget-killswitch")] + list(services),
                       {s["name"]: open_policy() for s in [svc("budget-killswitch")] + list(services)})


BUDGET = {"budgetDisplayName": "ownterminal £1 (kill switch)", "costAmount": 2, "budgetAmount": 1}
TEST = {**BUDGET, "budgetDisplayName": "TEST"}


class LockServicesTest(unittest.TestCase):
    def setUp(self):
        self.s = session(svc("ownterminal-backend-test"), svc("ownterminal-backend-live"))

    def lock(self, data):
        return lock_services(self.s, "p", "r", PREFIX, data)

    def test_real_budget_locks_every_prefixed_service(self):
        self.assertEqual(sorted(self.lock(BUDGET)), ["ownterminal-backend-live", "ownterminal-backend-test"])
        self.assertEqual(sorted(self.s.sets), ["ownterminal-backend-live", "ownterminal-backend-test"])

    def test_v3_round_trip(self):
        self.lock(BUDGET)
        iam_gets = [p for u, p in self.s.gets if u.endswith(":getIamPolicy")]
        self.assertEqual(iam_gets, [{"options.requestedPolicyVersion": 3}] * 2)
        for policy in self.s.sets.values():
            self.assertEqual(policy["version"], 3)
            self.assertEqual(policy["etag"], "e")
            self.assertEqual(policy["bindings"], [])

    def test_only_service_on_test_message_narrows(self):
        self.assertEqual(self.lock({**TEST, "onlyService": "ownterminal-backend-test"}), ["ownterminal-backend-test"])
        self.assertEqual(list(self.s.sets), ["ownterminal-backend-test"])

    def test_only_service_narrows_whatever_the_display_name(self):
        # Real budget notifications never carry onlyService, so its presence alone narrows.
        self.assertEqual(self.lock({**BUDGET, "onlyService": "ownterminal-backend-test"}), ["ownterminal-backend-test"])
        self.assertEqual(list(self.s.sets), ["ownterminal-backend-test"])

    def test_mistyped_test_display_name_with_only_service_narrows(self):
        for name in ["Test", "test", "TEST ", "TSET", "", None]:
            with self.subTest(budgetDisplayName=name):
                s = session(svc("ownterminal-backend-test"), svc("ownterminal-backend-live"))
                data = {**TEST, "budgetDisplayName": name, "onlyService": "ownterminal-backend-test"}
                self.assertEqual(lock_services(s, "p", "r", PREFIX, data), ["ownterminal-backend-test"])
                self.assertEqual(list(s.sets), ["ownterminal-backend-test"])

    def test_bad_only_service_on_any_message_locks_nothing(self):
        for data in [{**BUDGET, "onlyService": "ownterminal-backend-missing"}, {**BUDGET, "onlyService": None},
                     {**TEST, "budgetDisplayName": "Test", "onlyService": "budget-killswitch"}]:
            with self.subTest(data=data):
                s = session(svc("ownterminal-backend-test"), svc("ownterminal-backend-live"))
                with self.assertLogs("killswitch", level="ERROR"):
                    self.assertEqual(lock_services(s, "p", "r", PREFIX, data), [])
                self.assertEqual(s.sets, {})

    def test_test_message_without_only_service_locks_nothing(self):
        with self.assertLogs("killswitch", level="ERROR") as logs:
            self.assertEqual(self.lock(TEST), [])
        self.assertIn("TEST message without onlyService; locking nothing", logs.output[0])
        self.assertEqual(self.s.sets, {})
        self.assertFalse([u for u, _ in self.s.gets if u.endswith(":getIamPolicy")])

    def test_bad_only_service_locks_nothing(self):
        for bad in ["budget-killswitch",        # exists, outside the prefix
                    "ownterminal-backend-",         # the bare prefix
                    "ownterminal-backend-tes",      # prefix of a real name
                    "ownterminal-backend-test ",    # not an exact match
                    "ownterminal-backend-missing",  # unknown
                    "", None, 1, ["ownterminal-backend-test"], {"name": "ownterminal-backend-test"}]:
            with self.subTest(onlyService=bad):
                s = session(svc("ownterminal-backend-test"), svc("ownterminal-backend-live"))
                with self.assertLogs("killswitch", level="ERROR"):
                    self.assertEqual(lock_services(s, "p", "r", PREFIX, {**TEST, "onlyService": bad}), [])
                self.assertEqual(s.sets, {})
                self.assertFalse([u for u, _ in s.gets if u.endswith(":getIamPolicy")])

    def test_iam_check_off_logs_error(self):
        s = session(svc("ownterminal-backend-test", invokerIamDisabled=True))
        with self.assertLogs("killswitch", level="ERROR") as logs:
            self.assertEqual(lock_services(s, "p", "r", PREFIX, BUDGET), ["ownterminal-backend-test"])
        self.assertIn("KILL SWITCH: ownterminal-backend-test is public with IAM check off; cannot lock by IAM",
                      logs.output[0])

    def test_already_closed_is_not_rewritten(self):
        self.s.policies = {k: {"version": 1, "etag": "e"} for k in self.s.policies}
        self.assertEqual(self.lock(BUDGET), [])
        self.assertEqual(self.s.sets, {})

    def test_logs_what_it_removed_per_service(self):
        self.s.policies[f"{PARENT}/services/ownterminal-backend-live"] = {"etag": "e", "bindings": [
            {"role": "roles/run.invoker", "members": ["allUsers"]},
            {"role": "roles/run.servicesInvoker", "members": [SA],
             "condition": {"title": "weekdays", "expression": "true"}},
            {"role": "roles/run.admin", "members": ["user:a@example.com"]}]}
        with self.assertLogs("killswitch", level="WARNING") as logs:
            self.lock(BUDGET)
        lines = [r.getMessage() for r in logs.records]
        self.assertIn(f"KILL SWITCH: ownterminal-backend-test: removed roles/run.invoker: allUsers, {SA}", lines)
        self.assertIn("KILL SWITCH: ownterminal-backend-live: removed roles/run.invoker: allUsers; "
                      f"roles/run.servicesInvoker (if 'weekdays'): {SA}", lines)
        self.assertFalse([line for line in lines if "run.admin" in line])

    def test_nothing_logged_as_removed_when_the_set_fails(self):
        class Failing(FakeSession):
            def post(self, url, json):
                raise OSError("boom")

        s = Failing(self.s.services, self.s.policies)
        with self.assertLogs("killswitch", level="WARNING") as logs, self.assertRaises(RuntimeError):
            lock_services(s, "p", "r", PREFIX, BUDGET)
        self.assertFalse([r for r in logs.records if ": removed " in r.getMessage()])

    def test_follows_every_page_of_the_service_list(self):
        names = [f"ownterminal-backend-{i}" for i in range(5)]
        services = [svc(n) for n in names] + [svc("budget-killswitch"), svc("other-service")]
        s = FakeSession(services, {x["name"]: open_policy() for x in services}, page_size=2)
        self.assertEqual(sorted(lock_services(s, "p", "r", PREFIX, BUDGET)), names)
        list_calls = [p for u, p in s.gets if u == f"{RUN_API}/{PARENT}/services"]
        self.assertEqual(list_calls, [None, {"pageToken": "2"}, {"pageToken": "4"}, {"pageToken": "6"}])
        self.assertEqual(sorted(s.sets), names)

    def test_only_service_found_on_a_later_page(self):
        services = [svc("ownterminal-backend-a"), svc("ownterminal-backend-b"), svc("ownterminal-backend-test")]
        s = FakeSession(services, {x["name"]: open_policy() for x in services}, page_size=1)
        self.assertEqual(lock_services(s, "p", "r", PREFIX, {**TEST, "onlyService": "ownterminal-backend-test"}),
                         ["ownterminal-backend-test"])
        self.assertEqual(list(s.sets), ["ownterminal-backend-test"])

    def test_failed_service_list_raises_and_locks_nothing(self):
        s = FakeSession(self.s.services, self.s.policies, page_size=1, status={"list": 403})
        with self.assertRaises(HTTPError):
            lock_services(s, "p", "r", PREFIX, BUDGET)
        self.assertEqual(s.sets, {})

    def test_failed_policy_read_still_locks_the_others(self):
        s = FakeSession(self.s.services, self.s.policies, status={"get:ownterminal-backend-test": 500})
        with self.assertLogs("killswitch", level="ERROR") as logs, self.assertRaises(RuntimeError) as err:
            lock_services(s, "p", "r", PREFIX, BUDGET)
        self.assertEqual(list(s.sets), ["ownterminal-backend-live"])
        self.assertIn("could not lock ['ownterminal-backend-test']", str(err.exception))
        self.assertIn("failed to lock ownterminal-backend-test", logs.output[0])

    def test_failed_policy_write_raises_and_is_not_logged_as_removed(self):
        s = FakeSession(self.s.services, self.s.policies, status={"set:ownterminal-backend-live": 409})
        with self.assertLogs("killswitch", level="WARNING") as logs, self.assertRaises(RuntimeError) as err:
            lock_services(s, "p", "r", PREFIX, BUDGET)
        self.assertIn("could not lock ['ownterminal-backend-live'] (locked ['ownterminal-backend-test'])", str(err.exception))
        removed = [r.getMessage() for r in logs.records if ": removed " in r.getMessage()]
        self.assertEqual([m.split(":")[1].strip() for m in removed], ["ownterminal-backend-test"])

    def test_one_failure_does_not_stop_the_others(self):
        class Failing(FakeSession):
            def post(self, url, json):
                if "ownterminal-backend-test" in url:
                    raise OSError("boom")
                return super().post(url, json)

        s = Failing(self.s.services, self.s.policies)
        with self.assertLogs("killswitch", level="ERROR"), self.assertRaises(RuntimeError):
            lock_services(s, "p", "r", PREFIX, BUDGET)
        self.assertEqual(list(s.sets), ["ownterminal-backend-live"])


if __name__ == "__main__":
    unittest.main()
