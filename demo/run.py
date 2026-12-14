"""Run against a local Compose deployment with real Ollama models."""
import json
from getpass import getpass
from http.cookiejar import CookieJar
from urllib.parse import urlencode
import os
from pathlib import Path
import time
from urllib import request, error
import uuid

BASE = "http://127.0.0.1:8080"

client = request.build_opener(request.HTTPCookieProcessor(CookieJar()))
csrf = ""

def call(path, data=None, content_type="application/json"):
    if isinstance(data, dict):
        data = json.dumps(data).encode()
    req = request.Request(BASE + path, data, {"Content-Type": content_type})
    if csrf:
        req.add_header('X-CSRF-TOKEN', csrf)
    try:
        with client.open(req, timeout=900) as response:
            return json.loads(response.read() or 'null')
    except error.HTTPError as exc:
        raise RuntimeError(exc.read().decode()) from exc

def scored(event):
    for _ in range(120):
        if event["status"] == "SCORED":
            return event
        time.sleep(0.5)
        event = call("/api/events/" + event["id"])
    raise TimeoutError("Still pending. Check app, Kafka and Redis logs.")

if __name__ == "__main__":
    password = os.getenv('DEMO_ADMIN_PASSWORD') or getpass('Admin password: ')
    csrf = call('/api/session')['csrf']
    call('/api/login', urlencode(dict(username='admin',password=password)).encode(),
         'application/x-www-form-urlencoded')
    csrf = call('/api/session')['csrf']
    print("Indexing demo procurement policy...")
    clause = "Every invoice above INR 50000 must display a purchase order number."
    call("/api/policies", {"source": "Demo procurement manual", "section": "4.2", "body": clause})
    boundary = uuid.uuid4().hex
    pdf = Path(__file__).with_name("invoice.pdf").read_bytes()
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="invoice.pdf"\r\n'
            'Content-Type: application/pdf\r\n\r\n').encode() + pdf + f'\r\n--{boundary}--\r\n'.encode()
    print("Extracting and checking invoice...")
    result = scored(call("/api/invoices", body, "multipart/form-data; boundary=" + boundary))
    print(json.dumps(result, indent=2))
    assert result["invoice"]["number"] == "INV-042"
    assert "HIGH_VALUE_INR" in result["risk"]["flags"]
    assert any(f["citation"]["body"] == clause and f["verdict"] == "VIOLATION"
               for f in result["invoice"]["findings"]), "Check the policy verdict above"
    vendor = "Demo-" + uuid.uuid4().hex[:10]
    for amount in [100, 110, 90, 100, 1800]:
        event = scored(call("/api/events", {"id": str(uuid.uuid4()), "vendor": vendor,
                                            "amount": amount, "currency": "INR"}))
        print(amount, event["risk"])
    assert {"HIGH_VELOCITY", "AMOUNT_SPIKE"} <= set(event["risk"]["flags"])
    call('/api/logout', b'')
    print("Demo checks passed.")
