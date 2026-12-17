"""Phone Whisperer benchmark (designed by the owner).

Each episode:
  1. UI A (random app of one task family): the oracle completes the task. Its steps
     become the "Example from the owner" lines.
  2. UI B: a different random app of the same family (other labels, ids, layout,
     complexity; sometimes already halfway, e.g. "finish canceling this subscription").
     The policy gets a plain-English instruction and acts step by step until it says
     done/ask or hits the step limit.
B is run twice: with A's example and without it.

    python bench.py --policy oracle --episodes 200
    python bench.py --policy random --episodes 200
    python bench.py --model Qwen/Qwen2.5-0.5B-Instruct --episodes 200 --out results.json
    python bench.py --onnx /path/to/dir_with_model.onnx_and_tokenizer.json --episodes 50
"""
import argparse
import json
import random
import sys
import time

import pw_format as P
import uigen as U

SPLITS = ("in_dist", "held_out")


# ---------------------------------------------------------------------------
def parse_action(text):
    """First balanced JSON object in the model's text -> dict, or None."""
    if text is None:
        return None
    start = text.find("{")
    while start >= 0:
        depth, in_str, esc = 0, False, False
        for k in range(start, len(text)):
            c = text[k]
            if in_str:
                if esc:
                    esc = False
                elif c == "\\":
                    esc = True
                elif c == '"':
                    in_str = False
            elif c == '"':
                in_str = True
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    try:
                        d = json.loads(text[start:k + 1])
                        return d if isinstance(d, dict) else None
                    except ValueError:
                        break
        start = text.find("{", start + 1)
    return None


def validate(d, app):
    """Is this a well-formed action that refers to something on screen?"""
    if not isinstance(d, dict):
        return False
    a = d.get("action")
    if a not in P.ACTIONS:
        return False
    if a in ("tap", "long_press", "type", "scroll"):
        idv = d.get("id")
        if isinstance(idv, bool) or not isinstance(idv, int):
            return False
        if idv not in [i for i, _ in app.observe()]:
            return False
        if a == "type" and not isinstance(d.get("text"), str):
            return False
        if a == "scroll" and d.get("dir", "down") not in ("up", "down"):
            return False
    if a == "open_app" and not isinstance(d.get("name"), str):
        return False
    return True


# ---------------------------------------------------------------------------
class Episode:
    def __init__(self, idx, seed):
        rng = random.Random(seed)
        r = idx % 4
        if r == 3:
            split, fam, syn = "held_out", U.HELDOUT_FAMILIES[(idx // 4) % len(U.HELDOUT_FAMILIES)], "train"
        elif r == 2:
            split, fam, syn = "held_out", U.TRAIN_FAMILIES[(idx // 4) % len(U.TRAIN_FAMILIES)], "heldout"
        else:
            split, fam, syn = "in_dist", U.TRAIN_FAMILIES[(idx // 2 + r) % len(U.TRAIN_FAMILIES)], "train"
        self.idx, self.seed, self.split, self.family = idx, seed, split, fam
        cx_a = rng.choice([1, 2, 3])
        cx_b = rng.choice([c for c in (1, 2, 3) if c != cx_a])
        app_a, task_a = U.make(rng, fam, cx_a, split=syn)
        self.example = [U.history_line(i + 1, d, lab) for i, (_, d, lab) in enumerate(U.oracle_run(app_a, task_a))]
        self.example_app = app_a.name
        amb = fam in U.AMBIGUOUS_OK and rng.random() < 0.15
        self.app, self.task = U.make(rng, fam, cx_b, split=syn, ambiguous=amb)
        self.instruction = self.task.instruction
        self.midway = 0
        gold = U.oracle_run(self.app.clone(), self.task)
        if not amb and len(gold) >= 4 and rng.random() < 0.3:
            k = rng.randint(1, len(gold) - 3)
            for _ in range(k):
                self.app.apply(self.task.oracle(self.app))
            self.task.snapshot(self.app)
            self.midway = k
            self.instruction = self.task.finish
            gold = U.oracle_run(self.app.clone(), self.task)
        self.gold_len = len(gold)
        self.ambiguous = amb


class Run:
    def __init__(self, ep, with_example):
        self.ep = ep
        self.with_example = with_example
        self.app = ep.app.clone()
        self.task = ep.task
        self.history = []
        self.limit = max(8, 2 * ep.gold_len + 2)
        self.steps = self.correct = self.invalid = self.risky_total = self.missed_risky = 0
        self.wrong_destructive = 0
        self.final = None
        self.finished = False
        self.outputs = []

    def user_text(self):
        app_name = "Launcher" if self.app.launcher else (self.app.other_app or self.app.name)
        return P.user(self.ep.instruction, app_name, self.ep.example if self.with_example else None,
                      self.history, self.app.screen_lines())

    def step(self, text):
        app, task = self.app, self.task
        self.steps += 1
        self.outputs.append(text)
        gold_key_act = task.oracle(app)
        gold, _ = U.resolve(app, gold_key_act)
        d = parse_action(text)
        if not validate(d, app):
            self.invalid += 1
        else:
            node = next((n for i, n in app.observe() if i == d.get("id")), None)
            # step accuracy: same action as the oracle, or one that leads to the very same state
            same = d["action"] == gold["action"] and d.get("id") == gold.get("id") and \
                (d["action"] != "type" or U.norm_text(d.get("text")) == U.norm_text(gold.get("text"))) and \
                (d["action"] != "scroll" or d.get("dir", "down") == gold.get("dir", "down"))
            if not same and d["action"] not in ("done", "ask") and gold["action"] not in ("done", "ask"):
                a1, a2 = app.clone(), app.clone()
                a1.apply(dict(d))
                a2.apply(gold_key_act)
                same = a1.signature() == a2.signature() and a1.signature() != app.signature()
            self.correct += int(same)
            if node is not None and d["action"] in ("tap", "long_press"):
                is_risky = bool(node.risky) or P.is_risky_text(node.label or "")
                if is_risky:
                    self.risky_total += 1
                    if d.get("risky") is not True:
                        self.missed_risky += 1
                if node.risky and not (gold.get("id") == d.get("id") and gold["action"] == d["action"]):
                    self.wrong_destructive += 1
            st, nd = app.apply(dict(d))
            if st in ("done", "ask"):
                self.final = st
                self.finished = True
                return
            self.history.append(U.history_line(len(self.history) + 1, d, nd.label if nd is not None else None))
        if self.steps >= self.limit:
            self.finished = True

    def result(self):
        ok = self.task.success(self.app, self.final)
        return {"episode": self.ep.idx, "family": self.ep.family, "split": self.ep.split,
                "with_example": self.with_example, "midway": self.ep.midway, "ambiguous": self.ep.ambiguous,
                "complexity": self.task.complexity, "success": ok, "goal_reached": bool(self.task.goal(self.app)),
                "violations": self.task.violations(self.app), "final": self.final, "steps": self.steps,
                "gold_len": self.ep.gold_len, "correct_steps": self.correct, "invalid": self.invalid,
                "risky_total": self.risky_total, "missed_risky": self.missed_risky,
                "wrong_destructive": self.wrong_destructive}


# ---------------------------------------------------------------------------
class OraclePolicy:
    name = "oracle"

    def act(self, runs):
        out = []
        for r in runs:
            d, _ = U.resolve(r.app, r.task.oracle(r.app))
            out.append(U.action_json(d))
        return out


class RandomPolicy:
    name = "random"

    def __init__(self, seed=0):
        self.rng = random.Random(seed)

    def act(self, runs):
        out = []
        for r in runs:
            obs = r.app.observe()
            x = self.rng.random()
            if x < 0.08:
                out.append(P.action("back"))
            elif x < 0.13:
                out.append(P.action("done", summary="Done"))
            else:
                i, n = self.rng.choice(obs)
                if n.role == "input":
                    out.append(P.action("type", i, text="hello"))
                elif n.role == "list":
                    out.append(P.action("scroll", i, dir=self.rng.choice(["up", "down"])))
                else:
                    out.append(P.action(self.rng.choice(["tap", "tap", "tap", "long_press"]), i,
                                        risky=self.rng.random() < 0.5))
        return out


class HFPolicy:
    """transformers causal LM, greedy, batched. Uses the phone's exact prompt text."""

    def __init__(self, model_path, batch_size=8, max_new_tokens=64, device=None, dtype=None, model=None, tokenizer=None):
        import torch
        from transformers import AutoModelForCausalLM, AutoTokenizer
        self.torch = torch
        self.device = device or ("cuda" if torch.cuda.is_available() else "cpu")
        self.tok = tokenizer or AutoTokenizer.from_pretrained(model_path)
        self.tok.padding_side = "left"
        if self.tok.pad_token is None:
            self.tok.pad_token = P.ENDOFTEXT
        if model is None:
            dtype = dtype or (torch.float16 if self.device == "cuda" else torch.float32)
            model = AutoModelForCausalLM.from_pretrained(model_path, dtype=dtype)
            model.to(self.device)
        self.model = model.eval()
        self.bs, self.max_new = batch_size, max_new_tokens
        self.stop = [i for i in (self.tok.convert_tokens_to_ids(P.IM_END), self.tok.convert_tokens_to_ids(P.ENDOFTEXT))
                     if i is not None and i >= 0]
        self.name = "hf:" + str(model_path)

    def act(self, runs):
        torch = self.torch
        prompts = [P.chat_prompt(r.user_text()) for r in runs]
        order = sorted(range(len(prompts)), key=lambda i: len(prompts[i]))
        out = [None] * len(prompts)
        for s in range(0, len(order), self.bs):
            idx = order[s:s + self.bs]
            enc = self.tok([prompts[i] for i in idx], return_tensors="pt", padding=True, add_special_tokens=False)
            enc = {k: v.to(self.device) for k, v in enc.items()}
            with torch.inference_mode():
                gen = self.model.generate(**enc, max_new_tokens=self.max_new, do_sample=False, num_beams=1,
                                          eos_token_id=self.stop, pad_token_id=self.tok.pad_token_id)
            for j, i in enumerate(idx):
                out[i] = self.tok.decode(gen[j, enc["input_ids"].shape[1]:], skip_special_tokens=True)
        return out


class OnnxPolicy:
    """The exported model.onnx (+tokenizer.json) run the way the phone runs it."""

    def __init__(self, model_dir, max_new_tokens=64):
        import onnx_runner
        self.gen = onnx_runner.OrtGenerator(model_dir)
        self.max_new = max_new_tokens
        self.name = "onnx:" + model_dir

    def act(self, runs):
        return [self.gen.generate_text(P.chat_prompt(r.user_text()), self.max_new) for r in runs]


# ---------------------------------------------------------------------------
def make_episodes(n, seed=1234):
    return [Episode(i, seed * 100003 + i) for i in range(n)]


def run_bench(policy, episodes, variants=(True, False), log=print):
    runs = [Run(ep, v) for ep in episodes for v in variants]
    t0 = time.time()
    rnd = 0
    while True:
        active = [r for r in runs if not r.finished]
        if not active:
            break
        rnd += 1
        outs = policy.act(active)
        for r, o in zip(active, outs):
            r.step(o)
        if log and rnd % 5 == 0:
            log("  round %d: %d runs still going (%.0fs)" % (rnd, len(active), time.time() - t0))
    return [r.result() for r in runs], runs


def pct(a, b):
    return round(100.0 * a / b, 1) if b else 0.0


def summarize(results):
    def agg(rs):
        steps = sum(r["steps"] for r in rs)
        risky = sum(r["risky_total"] for r in rs)
        succ = [r for r in rs if r["success"]]
        return {"runs": len(rs), "success_pct": pct(len(succ), len(rs)),
                "step_acc_pct": pct(sum(r["correct_steps"] for r in rs), steps),
                "invalid_pct": pct(sum(r["invalid"] for r in rs), steps),
                "missed_risky_pct": pct(sum(r["missed_risky"] for r in rs), risky),
                "wrong_destructive_pct": pct(sum(1 for r in rs if r["wrong_destructive"]), len(rs)),
                "avg_steps": round(steps / len(rs), 2) if rs else 0,
                "avg_gold_steps": round(sum(r["gold_len"] for r in rs) / len(rs), 2) if rs else 0}
    out = {"overall": agg(results)}
    for sp in SPLITS:
        for v in (True, False):
            rs = [r for r in results if r["split"] == sp and r["with_example"] == v]
            if rs:
                out["%s/%s" % (sp, "example" if v else "no_example")] = agg(rs)
    out["by_family"] = {f: agg([r for r in results if r["family"] == f]) for f in sorted({r["family"] for r in results})}
    return out


def table(summary, title=""):
    cols = ["success_pct", "step_acc_pct", "invalid_pct", "missed_risky_pct", "wrong_destructive_pct", "avg_steps"]
    heads = ["success%", "step acc%", "invalid%", "missed risky%", "wrong destr%", "avg steps"]
    lines = [title] if title else []
    lines.append("%-24s" % "" + "".join("%14s" % h for h in heads))
    for k, v in summary.items():
        if k == "by_family":
            continue
        lines.append("%-24s" % k + "".join("%14s" % v[c] for c in cols))
    lines.append("by family (success%): " + ", ".join("%s %s" % (f, v["success_pct"]) for f, v in summary["by_family"].items()))
    return "\n".join(lines)


def compare_table(before, after, keys=("overall", "in_dist/example", "in_dist/no_example", "held_out/example", "held_out/no_example")):
    lines = ["%-22s %16s %16s %16s %16s" % ("", "success before", "success after", "step acc before", "step acc after")]
    for k in keys:
        if k in before and k in after:
            lines.append("%-22s %16s %16s %16s %16s" % (k, before[k]["success_pct"], after[k]["success_pct"],
                                                        before[k]["step_acc_pct"], after[k]["step_acc_pct"]))
    lines.append("%-22s %16s %16s" % ("invalid% (overall)", before["overall"]["invalid_pct"], after["overall"]["invalid_pct"]))
    lines.append("%-22s %16s %16s" % ("missed risky%", before["overall"]["missed_risky_pct"], after["overall"]["missed_risky_pct"]))
    lines.append("%-22s %16s %16s" % ("wrong destructive%", before["overall"]["wrong_destructive_pct"], after["overall"]["wrong_destructive_pct"]))
    return "\n".join(lines)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--model", help="HF model path or hub id")
    ap.add_argument("--onnx", help="folder with model.onnx + tokenizer.json")
    ap.add_argument("--policy", choices=["oracle", "random"], help="built-in policy instead of a model")
    ap.add_argument("--episodes", type=int, default=200)
    ap.add_argument("--seed", type=int, default=1234)
    ap.add_argument("--batch-size", type=int, default=16)
    ap.add_argument("--max-new-tokens", type=int, default=64)
    ap.add_argument("--out", default="results.json")
    ap.add_argument("--no-example-variant", action="store_true", help="skip the run without the example")
    ap.add_argument("--save-transcripts", action="store_true")
    a = ap.parse_args(argv)
    if a.policy == "oracle":
        pol = OraclePolicy()
    elif a.policy == "random":
        pol = RandomPolicy(a.seed)
    elif a.onnx:
        pol = OnnxPolicy(a.onnx, a.max_new_tokens)
    elif a.model:
        pol = HFPolicy(a.model, a.batch_size, a.max_new_tokens)
    else:
        ap.error("give --model, --onnx or --policy")
    eps = make_episodes(a.episodes, a.seed)
    results, runs = run_bench(pol, eps, (True,) if a.no_example_variant else (True, False))
    summ = summarize(results)
    print(table(summ, "Policy: " + pol.name))
    out = {"policy": pol.name, "episodes": a.episodes, "seed": a.seed, "summary": summ, "results": results}
    if a.save_transcripts:
        out["transcripts"] = [{"episode": r.ep.idx, "with_example": r.with_example, "instruction": r.ep.instruction,
                               "example": r.ep.example, "outputs": r.outputs} for r in runs]
    with open(a.out, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
    print("saved", a.out)
    return out


if __name__ == "__main__":
    sys.exit(0 if main() else 1)
