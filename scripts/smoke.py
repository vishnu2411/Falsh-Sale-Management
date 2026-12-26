#!/usr/bin/env python3
"""Checks that every endpoint of a running system answers as contracts/openapi.yaml says.

    python3 scripts/smoke.py http://localhost

Seeds a product called smoke-test. Set PAYMENT_WEBHOOK_SECRET to also check a correctly signed webhook, and OPS_TOKEN
to also check the AI tools.
"""
import hashlib
import hmac
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

NAME = "smoke-test"
STOCK = 10
SERVICES = 6
ERROR = ("error", "message", "correlation_id")
FINAL = ("CONFIRMED", "CANCELLED", "REFUNDED")
RESERVE = {"store_id": NAME, "product_id": NAME, "qty": 1}
UNKNOWN_PRODUCT = {**RESERVE, "product_id": "none"}


class Smoke:
    """Calls the system, prints one line per check and counts the failures."""

    def __init__(self, base):
        self.base = base
        self.failures = 0

    def call(self, method, path, body=None, headers=None):
        """Returns the status, the parsed JSON and the headers. Bytes are sent exactly as they are."""
        data = body if isinstance(body, bytes) or body is None else json.dumps(body).encode()
        request = urllib.request.Request(
            self.base + path, data, {"Content-Type": "application/json", **(headers or {})}, method=method)
        try:
            response = urllib.request.urlopen(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        raw = response.read()
        return response.status, json.loads(raw) if raw else None, response.headers

    def report(self, passed, what):
        self.failures += not passed
        print(f"{'ok  ' if passed else 'FAIL'} {what}")

    def check(self, what, result, status, *fields):
        """Expects this status and these fields. Returns the body."""
        got, body, _ = result
        missing = [field for field in fields if not isinstance(body, dict) or field not in body]
        passed = got == status and not missing
        self.report(passed, f"{what}: {got}" + ("" if passed else f", expected {status} with {fields}, got {body}"))
        return body

    def products(self):
        return self.call("GET", f"/api/stores/{NAME}/products")


def bearer(user):
    return {"Authorization": "Bearer " + user["token"]}


def wait_until(question, seconds, pause):
    """Asks until the answer is truthy or the time is up. Returns the last answer and how long it took."""
    started = time.time()
    while not (answer := question()) and time.time() - started < seconds:
        time.sleep(pause)
    return answer, time.time() - started


def check_setup(smoke):
    seed = {"store_id": NAME, "product_id": NAME, "stock": STOCK, "users": 2}
    users = smoke.check("setup seeds stock", smoke.call("POST", "/api/eval/setup", seed), 200, "users")["users"]
    smoke.check("setup rejects a bad body", smoke.call("POST", "/api/eval/setup", {}), 400, *ERROR)
    return users


def check_reserve(smoke, auth):
    def reserve(body, headers=auth):
        return smoke.call("POST", "/api/cart/reserve", body, headers)

    def shown_stock():
        return next((product["stock"] for product in smoke.products()[1]["products"] if product["product_id"] == NAME), None)

    smoke.check("products are public", smoke.products(), 200, "store_id", "products")
    smoke.check("reserve needs a token", reserve(RESERVE, None), 401, *ERROR)
    smoke.check("reserve rejects a bad body", reserve({}), 400, *ERROR)
    smoke.check("reserve holds stock", reserve(RESERVE), 201, "reservation_id", "expires_at")

    # The product list follows through Kafka, so give it a few seconds.
    shown, seconds = wait_until(lambda: shown_stock() == STOCK - 1, 30, 0.1)
    smoke.report(shown, f"product list shows the reservation: {shown_stock()} left, after {seconds:.1f} s")

    smoke.check("reserve refuses more than is left", reserve({**RESERVE, "qty": STOCK}), 409, *ERROR)
    smoke.check("reserve does not know the product", reserve(UNKNOWN_PRODUCT), 404, *ERROR)


def check_checkout(smoke, auth):
    """Returns the last order."""
    def checkout(reservation, headers):
        return smoke.call("POST", "/api/checkout", {"reservation_id": reservation}, headers)

    def final_status(order):
        status = smoke.call("GET", "/api/orders/" + order["id"], None, auth)[1]["status"]
        return status if status in FINAL else None

    smoke.check("checkout needs a token", checkout(NAME, {"Idempotency-Key": "k"}), 401, *ERROR)
    smoke.check("checkout needs an Idempotency-Key", checkout(NAME, auth), 400, *ERROR)
    smoke.check("checkout does not know the reservation", checkout(NAME, {**auth, "Idempotency-Key": "k"}), 404, *ERROR)

    # The mock provider declines a few payments on purpose, so allow another try.
    for _ in range(5):
        held = smoke.call("POST", "/api/cart/reserve", RESERVE, auth)[1]["reservation_id"]
        key = {**auth, "Idempotency-Key": held}
        order = smoke.check("checkout makes an order", checkout(held, key), 201, "id", "status")
        again = smoke.check("checkout can be repeated", checkout(held, key), 201, "id")
        if again["id"] != order["id"]:
            smoke.report(False, "a repeated checkout returns the same order")
        status, seconds = wait_until(lambda: final_status(order), 60, 0.2)
        print(f"     order ended as {status} after {seconds:.1f} s")
        if status == "CONFIRMED":
            break
    smoke.report(status == "CONFIRMED", "a paid order is confirmed")
    smoke.check("a key cannot be reused for something else", checkout(order["id"], key), 422, *ERROR)
    return order


def check_orders(smoke, order, auth, other_auth):
    path = "/api/orders/" + order["id"]
    smoke.check("orders are private", smoke.call("GET", path, None, other_auth), 404, *ERROR)
    smoke.check("orders need a token", smoke.call("GET", "/api/orders/none"), 401, *ERROR)
    smoke.check("unknown order", smoke.call("GET", "/api/orders/none", None, auth), 404, *ERROR)


def check_webhook(smoke, order, secret):
    body = json.dumps({"event_id": NAME, "order_id": order["id"], "status": "succeeded"}).encode()

    def send(signing_secret):
        now = str(int(time.time()))
        signature = hmac.new(signing_secret.encode(), now.encode() + b"." + body, hashlib.sha256).hexdigest()
        return smoke.call("POST", "/api/payments/webhook", body, {"X-Signature": f"t={now},v1={signature}"})

    smoke.check("webhook rejects a wrong signature", send("wrong"), 401, *ERROR)
    if secret:
        smoke.check("a repeated webhook is accepted", send(secret), 200, "received")


def check_restock(smoke):
    def suggestions():
        return smoke.call("GET", "/api/restock-suggestions?store_id=" + NAME)

    smoke.check("restock suggestions are public", suggestions(), 200, "suggestions")
    found, _ = wait_until(lambda: suggestions()[1]["suggestions"], 30, 0.5)
    smoke.report(bool(found), f"a product that sells is suggested: {found[:1]}")
    smoke.check("restock suggestions reject a bad question",
                smoke.call("GET", "/api/restock-suggestions?limit=0"), 400, *ERROR)


def check_incident_report(smoke):
    def ask(question):
        return smoke.call("GET", "/api/incident-report?question=" + urllib.parse.quote(question))

    smoke.check("anyone can ask what went wrong", ask("Why did checkout errors spike 10 minutes ago?"), 200,
                "from", "requests", "likely_causes", "buyers_saw")
    # The counts come from the edge proxy, which is read every few seconds.
    counted, _ = wait_until(lambda: ask("the last minutes")[1].get("requests"), 20, 1)
    smoke.report(bool(counted), f"it counts the requests to this site: {counted}")
    smoke.check("an unclear time is refused", ask("yesterday"), 400, *ERROR)
    with urllib.request.urlopen(smoke.base + "/what-went-wrong", timeout=20) as page:
        smoke.report(page.status == 200 and b"<h1>What went wrong?</h1>" in page.read(), "the page for that opens")


def check_ai_tools(smoke, auth, ops_token):
    question = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "system_health", "arguments": {}}}
    smoke.check("AI tools need their token", smoke.call("POST", "/mcp", question, auth), 401, *ERROR)
    if ops_token:
        ops = {"Authorization": "Bearer " + ops_token, "Accept": "application/json, text/event-stream"}
        answer = smoke.check("AI tools answer", smoke.call("POST", "/mcp", question, ops), 200, "result")
        up = json.loads(answer["result"]["content"][0]["text"])["services_up"]
        smoke.report(len(up) == SERVICES, f"services up: {up}")


def check_edge(smoke, order, auth):
    with urllib.request.urlopen(smoke.base + "/", timeout=20) as home:
        smoke.report(home.status == 200 and b"<h1>Flash Sale Management</h1>" in home.read(), "the home page opens")
    smoke.check("internal paths stay private", smoke.call("GET", "/actuator/health"), 404, *ERROR)
    smoke.check("metrics stay private", smoke.call("GET", "/actuator/prometheus"), 404, *ERROR)
    smoke.check("the dashboard is up", smoke.call("GET", "/grafana/api/health"), 200, "database")
    internal = f"/internal/reservations/{order['reservation_id']}/checkout"
    smoke.check("internal calls stay private", smoke.call("POST", internal, None, auth), 404, *ERROR)

    caches = [smoke.products()[2].get("X-Cache") for _ in range(3)]
    smoke.report("hit" in caches, f"the product list is cached: {caches}")
    answer = smoke.call("GET", f"/api/stores/{NAME}/products", None, {"X-Correlation-ID": "smoke-1"})
    echoed = answer[2].get("X-Correlation-ID")
    smoke.report(echoed == "smoke-1", f"correlation ID comes back: {echoed}")


def check_rate_limit(smoke, auth, other_auth):
    # For a product that does not exist, so that no stock is taken. The other user keeps their own allowance.
    def ask(headers):
        return smoke.call("POST", "/api/cart/reserve", UNKNOWN_PRODUCT, headers)

    with ThreadPoolExecutor(50) as threads:
        answers = list(threads.map(lambda _: ask(other_auth), range(400)))
    refused = next((answer for answer in answers if answer[0] == 429), answers[-1])
    smoke.check("one user is slowed down", refused, 429, *ERROR)
    if not refused[2].get("Retry-After"):
        smoke.report(False, "the refusal says when to come back")
    smoke.check("others are not", ask(auth), 404, *ERROR)


def main():
    smoke = Smoke((sys.argv[1] if len(sys.argv) > 1 else "http://localhost").rstrip("/"))
    auth, other_auth = (bearer(user) for user in check_setup(smoke))
    check_reserve(smoke, auth)
    order = check_checkout(smoke, auth)
    check_orders(smoke, order, auth, other_auth)
    check_webhook(smoke, order, os.environ.get("PAYMENT_WEBHOOK_SECRET"))
    check_restock(smoke)
    check_incident_report(smoke)
    check_ai_tools(smoke, auth, os.environ.get("OPS_TOKEN"))
    check_edge(smoke, order, auth)
    check_rate_limit(smoke, auth, other_auth)
    print("All checks passed" if not smoke.failures else f"{smoke.failures} checks failed")
    return bool(smoke.failures)


if __name__ == "__main__":
    sys.exit(main())
