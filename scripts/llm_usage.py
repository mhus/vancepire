#!/usr/bin/env python3
"""Sum LLM token usage from a brain.log: calls, tokens, max context, cost.

usage: llm_usage.py <brain.log> <price-in-per-M> <price-out-per-M> [--json]

Reads the "[tokens] OpenAiTokenUsage {...}" lines the brain writes for each
model call. Max context is the largest input token count of a single call;
max_total is the largest input+output of a single call (what the model window must hold).
"""
import json
import re
import sys


def measure(path, price_in, price_out):
    calls = tokens_in = tokens_out = cached = max_ctx = max_total = 0
    with open(path, errors="replace") as fh:
        for line in fh:
            if "[tokens]" not in line:
                continue
            i = re.search(r"inputTokenCount = (\d+)", line)
            o = re.search(r"outputTokenCount = (\d+)", line)
            if not i or not o:
                continue
            c = re.search(r"cachedTokens = (\d+)", line)
            calls += 1
            tokens_in += int(i.group(1))
            tokens_out += int(o.group(1))
            cached += int(c.group(1)) if c else 0
            max_ctx = max(max_ctx, int(i.group(1)))
            max_total = max(max_total, int(i.group(1)) + int(o.group(1)))
    cost = (tokens_in * price_in + tokens_out * price_out) / 1e6
    return {"calls": calls, "in": tokens_in, "out": tokens_out, "cached": cached,
            "max_context": max_ctx, "max_total": max_total, "cost_usd": round(cost, 6)}


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if a != "--json"]
    result = measure(args[0], float(args[1]), float(args[2]))
    if "--json" in sys.argv:
        print(json.dumps(result))
    else:
        print("calls={calls} in={in} (cached {cached}) out={out} "
              "max_context={max_context} max_in+out={max_total} cost=${cost_usd}".format(**result))
