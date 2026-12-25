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
import urllib.request
from concurrent.futures import ThreadPoolExecutor

base = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost").rstrip("/")
failures = 0


def call(method, path, body=None, headers=None):
    data = body if isinstance(body, bytes) else None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(base + path, data, {"Content-Type": "application/json", **(headers or {})}, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=20)
    except urllib.error.HTTPError as error:
        response = error
    raw = response.read()
    return response.status, json.loads(raw) if raw else None, response.headers


def check(what, result, status, *fields):
    global failures
    got, body, _ = result
    missing = [field for field in fields if not isinstance(body, dict) or field not in body]
    passed = got == status and not missing
    failures += not passed
    print(f"{'ok  ' if passed else 'FAIL'} {what}: {got}" + ("" if passed else f", expected {status} with {fields}, got {body}"))
    return body


ERROR = ("error", "message", "correlation_id")
seed = {"store_id": "smoke-test", "product_id": "smoke-test", "stock": 10, "users": 2}
users = check("setup seeds stock", call("POST", "/api/eval/setup", seed), 200, "users")["users"]
auth = {"Authorization": "Bearer " + users[0]["token"]}
reserve = {"store_id": "smoke-test", "product_id": "smoke-test", "qty": 1}
checkout = {"reservation_id": "smoke-test"}

check("setup rejects a bad body", call("POST", "/api/eval/setup", {}), 400, *ERROR)
check("products are public", call("GET", "/api/stores/smoke-test/products"), 200, "store_id", "products")
check("reserve needs a token", call("POST", "/api/cart/reserve", reserve), 401, *ERROR)
check("reserve rejects a bad body", call("POST", "/api/cart/reserve", {}, auth), 400, *ERROR)
check("reserve holds stock", call("POST", "/api/cart/reserve", reserve, auth), 201, "reservation_id", "expires_at")

# The product list follows through Kafka, so give it a few seconds.
stock, started = None, time.time()
while stock != 9 and time.time() - started < 30:
    time.sleep(0.1)
    listed = call("GET", "/api/stores/smoke-test/products")[1]["products"]
    stock = next((product["stock"] for product in listed if product["product_id"] == "smoke-test"), None)
failures += stock != 9
print(f"{'ok  ' if stock == 9 else 'FAIL'} product list shows the reservation: {stock} left, after {time.time() - started:.1f} s")

check("reserve refuses more than is left", call("POST", "/api/cart/reserve", {**reserve, "qty": 10}, auth), 409, *ERROR)
check("reserve does not know the product", call("POST", "/api/cart/reserve", {**reserve, "product_id": "none"}, auth), 404, *ERROR)
check("checkout needs a token", call("POST", "/api/checkout", checkout, {"Idempotency-Key": "k"}), 401, *ERROR)
check("checkout needs an Idempotency-Key", call("POST", "/api/checkout", checkout, auth), 400, *ERROR)
check("checkout does not know the reservation", call("POST", "/api/checkout", checkout, {**auth, "Idempotency-Key": "k"}), 404, *ERROR)

# The mock provider declines a few payments on purpose, so allow another try.
for attempt in range(5):
    held = call("POST", "/api/cart/reserve", reserve, auth)[1]["reservation_id"]
    buy, key = {"reservation_id": held}, {**auth, "Idempotency-Key": held}
    order = check("checkout makes an order", call("POST", "/api/checkout", buy, key), 201, "id", "status")
    again = check("checkout can be repeated", call("POST", "/api/checkout", buy, key), 201, "id")
    failures += again["id"] != order["id"]
    status, started = order["status"], time.time()
    while status not in ("CONFIRMED", "CANCELLED", "REFUNDED") and time.time() - started < 60:
        time.sleep(0.2)
        status = call("GET", "/api/orders/" + order["id"], None, auth)[1]["status"]
    print(f"     order ended as {status} after {time.time() - started:.1f} s")
    if status == "CONFIRMED":
        break
failures += status != "CONFIRMED"
print(f"{'ok  ' if status == 'CONFIRMED' else 'FAIL'} a paid order is confirmed")
check("a key cannot be reused for something else", call("POST", "/api/checkout", {"reservation_id": order["id"]}, key), 422, *ERROR)
check("orders are private", call("GET", "/api/orders/" + order["id"], None, {"Authorization": "Bearer " + users[1]["token"]}), 404, *ERROR)
check("orders need a token", call("GET", "/api/orders/none"), 401, *ERROR)
check("unknown order", call("GET", "/api/orders/none", None, auth), 404, *ERROR)

webhook = json.dumps({"event_id": "smoke-test", "order_id": order["id"], "status": "succeeded"}).encode()
now = str(int(time.time()))


def signature(secret):
    return {"X-Signature": f"t={now},v1=" + hmac.new(secret.encode(), now.encode() + b"." + webhook, hashlib.sha256).hexdigest()}


check("webhook rejects a wrong signature", call("POST", "/api/payments/webhook", webhook, signature("wrong")), 401, *ERROR)
if os.environ.get("PAYMENT_WEBHOOK_SECRET"):
    check("a repeated webhook is accepted",
          call("POST", "/api/payments/webhook", webhook, signature(os.environ["PAYMENT_WEBHOOK_SECRET"])), 200, "received")

restock, started = check("restock suggestions are public", call("GET", "/api/restock-suggestions?store_id=smoke-test"), 200, "suggestions"), time.time()
while not restock["suggestions"] and time.time() - started < 30:
    time.sleep(0.5)
    restock = call("GET", "/api/restock-suggestions?store_id=smoke-test")[1]
failures += not restock["suggestions"]
print(f"{'ok  ' if restock['suggestions'] else 'FAIL'} a product that sells is suggested: {restock['suggestions'][:1]}")
check("restock suggestions reject a bad question", call("GET", "/api/restock-suggestions?limit=0"), 400, *ERROR)

tools = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "system_health", "arguments": {}}}
check("AI tools need their token", call("POST", "/mcp", tools, auth), 401, *ERROR)
if os.environ.get("OPS_TOKEN"):
    ops = {"Authorization": "Bearer " + os.environ["OPS_TOKEN"], "Accept": "application/json, text/event-stream"}
    health = check("AI tools answer", call("POST", "/mcp", tools, ops), 200, "result")
    health = json.loads(health["result"]["content"][0]["text"])
    failures += len(health["services_up"]) != 6
    print(f"{'ok  ' if len(health['services_up']) == 6 else 'FAIL'} services up: {health['services_up']}")

with urllib.request.urlopen(base + "/", timeout=20) as home:
    found = home.status == 200 and b"<h1>Flash Sale Management</h1>" in home.read()
failures += not found
print(f"{'ok  ' if found else 'FAIL'} the home page opens")
check("internal paths stay private", call("GET", "/actuator/health"), 404, *ERROR)
check("metrics stay private", call("GET", "/actuator/prometheus"), 404, *ERROR)
check("the dashboard is up", call("GET", "/grafana/api/health"), 200, "database")
check("internal calls stay private", call("POST", f"/internal/reservations/{held}/checkout", None, auth), 404, *ERROR)

caches = [call("GET", "/api/stores/smoke-test/products")[2].get("X-Cache") for _ in range(3)]
failures += "hit" not in caches
print(f"{'ok  ' if 'hit' in caches else 'FAIL'} the product list is cached: {caches}")

# For a product that does not exist, so that no stock is taken. The other user keeps their own allowance.
flood = {"Authorization": "Bearer " + users[1]["token"]}
with ThreadPoolExecutor(50) as threads:
    answers = list(threads.map(lambda _: call("POST", "/api/cart/reserve", {**reserve, "product_id": "none"}, flood), range(400)))
refused = next((answer for answer in answers if answer[0] == 429), answers[-1])
check("one user is slowed down", refused, 429, *ERROR)
failures += not refused[2].get("Retry-After")
check("others are not", call("POST", "/api/cart/reserve", {**reserve, "product_id": "none"}, auth), 404, *ERROR)

echoed = call("GET", "/api/stores/smoke-test/products", None, {"X-Correlation-ID": "smoke-1"})[2].get("X-Correlation-ID")
failures += echoed != "smoke-1"
print(f"{'ok  ' if echoed == 'smoke-1' else 'FAIL'} correlation ID comes back: {echoed}")

print("All checks passed" if not failures else f"{failures} checks failed")
sys.exit(bool(failures))
