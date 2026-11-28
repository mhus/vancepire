#!/usr/bin/env python3
"""Zem Z0 spike — live wire facts for System-One decision models.

Usage: spike.py <target> <case>   (target: or-systemone | or-alpha | ollama)
Writes raw request/response pairs to out/<target>-<case>.json.
The OpenRouter key is read from confidential/init-settings.yaml and never printed.
"""
import json, os, sys, time, urllib.request, urllib.error

ROOT = "."
OUT = os.path.join(os.path.dirname(__file__), "out")
os.makedirs(OUT, exist_ok=True)


def or_key():
    lines = open(os.path.join(ROOT, "confidential/init-settings.yaml")).read().splitlines()
    for i, l in enumerate(lines):
        if l.strip().startswith("ai.provider.openrouter.apiKey:"):
            for j in range(i + 1, i + 4):
                if lines[j].strip().startswith("value:"):
                    return lines[j].split("value:", 1)[1].strip()
    raise SystemExit("no openrouter key")


TARGETS = {
    "or-systemone": ("https://openrouter.ai/api/v1/systemone", "typesafe/jev-1.13", True),
    "or-alpha": ("https://openrouter.ai/api/alpha/decisions", "typesafe/jev-1.13", True),
    "ollama": ("http://localhost:11434/v1/systemone", "nimble", False),
}


def post(url, body, auth, timeout=60):
    data = json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method="POST")
    req.add_header("Content-Type", "application/json")
    if auth:
        req.add_header("Authorization", "Bearer " + or_key())
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode()
            status = r.status
            headers = dict(r.headers)
    except urllib.error.HTTPError as e:
        raw = e.read().decode(errors="replace")
        status = e.code
        headers = dict(e.headers)
    ms = int((time.time() - t0) * 1000)
    try:
        parsed = json.loads(raw)
    except Exception:
        parsed = None
    return {"status": status, "ms": ms, "body": parsed if parsed is not None else raw[:2000],
            "headers": {k: v for k, v in headers.items() if k.lower().startswith(("x-ratelimit", "retry-after", "content-type"))}}


SUPPORT_STATE = {"message": "My card was charged twice for the same order and I need a refund.", "channel": "support"}
BASIC_Q = {
    "is_billing": {"type": "noul", "instructions": "Is this a billing-related request?",
                   "criteria": {"true": "The message concerns a charge, payment, invoice, or refund.",
                                "false": "The message does not concern billing."}},
    "intent": {"type": "choice", "instructions": "Which intent best matches `message`?",
               "criteria": {"refund": "The customer requests a refund.",
                            "duplicate_charge": "The customer reports being charged more than once.",
                            "other": "Another request."}},
    "urgency": {"type": "score", "instructions": "How urgent is the request?",
                "criteria": ["Can wait", "Needs attention soon", "Urgent"]},
}


def cases(model):
    c = {}
    c["basic"] = {"model": model, "state": SUPPORT_STATE, "questions": BASIC_Q}
    c["noul-nocriteria"] = {"model": model, "state": SUPPORT_STATE,
                            "questions": {"q": {"type": "noul", "instructions": "Is this a billing-related request?"}}}
    c["noul-trueonly"] = {"model": model, "state": SUPPORT_STATE,
                          "questions": {"q": {"type": "noul", "instructions": "Is this a billing-related request?",
                                              "criteria": {"true": "It concerns money."}}}}
    c["state-string"] = {"model": model, "state": "My card was charged twice.",
                         "questions": {"q": BASIC_Q["is_billing"]}}
    c["state-array"] = {"model": model, "state": ["first: hello", {"message": "charged twice"}],
                        "questions": {"q": BASIC_Q["is_billing"]}}
    c["state-null"] = {"model": model, "state": None, "questions": {"q": BASIC_Q["is_billing"]}}
    c["unknown-field"] = {"model": model, "state": SUPPORT_STATE, "questions": {"q": BASIC_Q["is_billing"]},
                          "temperature": 0}
    c["choice-256"] = {"model": model, "state": SUPPORT_STATE,
                       "questions": {"q": {"type": "choice", "instructions": "Pick a code.",
                                           "criteria": {f"o{i}": f"option {i}" for i in range(256)}}}}
    c["choice-255"] = {"model": model, "state": SUPPORT_STATE,
                       "questions": {"q": {"type": "choice", "instructions": "Pick a code.",
                                           "criteria": {f"o{i}": f"option {i}" for i in range(255)}}}}
    c["score-11"] = {"model": model, "state": SUPPORT_STATE,
                     "questions": {"q": {"type": "score", "instructions": "Rate urgency.",
                                         "criteria": [f"level {i}" for i in range(11)]}}}
    c["score-objects"] = {"model": model, "state": SUPPORT_STATE,
                          "questions": {"q": {"type": "score", "instructions": "Rate urgency.",
                                              "criteria": [{"label": "low", "what": "can wait a week"},
                                                           {"label": "high", "what": "needs action today"}]}}}
    c["choice-missing-criteria"] = {"model": model, "state": SUPPORT_STATE,
                                    "questions": {"q": {"type": "choice", "instructions": "Pick."}}}
    c["bad-type"] = {"model": model, "state": SUPPORT_STATE,
                     "questions": {"q": {"type": "predicate", "instructions": "Is it billing?"}}}
    c["bad-model"] = {"model": "typesafe/does-not-exist", "state": SUPPORT_STATE, "questions": {"q": BASIC_Q["is_billing"]}}
    c["empty-questions"] = {"model": model, "state": SUPPORT_STATE, "questions": {}}
    c["many-questions-40"] = {"model": model, "state": SUPPORT_STATE,
                              "questions": {f"q{i}": {"type": "noul", "instructions": f"Does `message` mention the number {i}?"}
                                            for i in range(40)}}
    c["dotted-name"] = {"model": model, "state": SUPPORT_STATE, "questions": {"a.b": BASIC_Q["is_billing"]}}
    return c


def run(target, case):
    url, model, auth = TARGETS[target]
    body = cases(model)[case]
    res = post(url, body, auth)
    out = {"target": target, "case": case, "url": url, "request": body if case not in ("choice-256", "choice-255", "many-questions-40") else "<large>", "response": res}
    with open(os.path.join(OUT, f"{target}-{case}.json"), "w") as f:
        json.dump(out, f, indent=2, ensure_ascii=False)
    b = res["body"]
    summary = json.dumps(b, ensure_ascii=False)
    print(f"{target:13} {case:24} {res['status']} {res['ms']:5}ms  {summary[:300]}")


if __name__ == "__main__":
    target = sys.argv[1]
    names = sys.argv[2:] or list(cases("x").keys())
    for n in names:
        run(target, n)
