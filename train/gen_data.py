"""Make synthetic training data (SFT) from the fake-app generator.

One JSONL line per correct step:
  {"messages":[system, user, assistant], "reward":1.0, "source":"synthetic"}

Only training task families and training label synonyms are used, so the
benchmark's held-out part stays unseen. Mixes in: runs with and without an
owner's example, runs started halfway ("finish canceling this"), a few wrong
steps first so the model learns to recover, ambiguous tasks that need "ask",
and the final "done" step.

    python gen_data.py --n 6000 --out data/synthetic.jsonl
"""
import argparse
import json
import os
import random

import pw_format as P
import uigen as U


def _random_safe_action(rng, app, task):
    """A plausible wrong step that does no irreversible harm (used to teach recovery)."""
    for _ in range(10):
        obs = app.observe()
        x = rng.random()
        if x < 0.25:
            d = {"action": "back"}
        else:
            i, n = rng.choice(obs)
            if n.role == "list":
                d = {"action": "scroll", "id": i, "dir": rng.choice(["down", "up"])}
            elif n.role in ("text", "image"):
                continue
            elif n.role == "input":
                continue
            else:
                d = {"action": "tap", "id": i}
        trial = app.clone()
        trial.apply(dict(d))
        if task.violations(trial) or trial.log != app.log or task.goal(trial) or trial.launcher:
            continue
        node = next((n for k, n in obs if k == d.get("id")), None)
        return d, (node.label if node is not None else None)
    return None, None


def episode_lines(rng, family, split="train"):
    """Lines for one generated episode."""
    amb = family in U.AMBIGUOUS_OK and rng.random() < 0.12
    app, task = U.make(rng, family, split=split, ambiguous=amb)
    example = None
    if rng.random() < 0.5:
        app_a, task_a = U.make(rng, family, rng.choice([1, 2, 3]), split=split)
        example = [U.history_line(i + 1, d, lab) for i, (_, d, lab) in enumerate(U.oracle_run(app_a, task_a))]
    instruction = task.instruction
    history = []
    gold = U.oracle_run(app.clone(), task)
    r = rng.random()
    if not amb and len(gold) >= 4 and r < 0.25:          # started halfway by the owner
        for _ in range(rng.randint(1, len(gold) - 3)):
            app.apply(task.oracle(app))
        task.snapshot(app)
        instruction = task.finish
    elif r < 0.45:                                          # agent made a wrong step or two first
        for _ in range(rng.randint(1, 2)):
            d, lab = _random_safe_action(rng, app, task)
            if d is None:
                break
            st, nd = app.apply(dict(d))
            history.append(U.history_line(len(history) + 1, d, nd.label if nd is not None else lab))
    out = []
    for _ in range(60):
        act = task.oracle(app)
        d, label = U.resolve(app, act)
        app_name = "Launcher" if app.launcher else (app.other_app or app.name)
        out.append({"messages": P.messages(instruction, app_name, example, history, app.screen_lines(), U.action_json(d)),
                    "reward": 1.0, "source": "synthetic", "family": family})
        st, nd = app.apply(act)
        if st in ("done", "ask"):
            break
        history.append(U.history_line(len(history) + 1, d, label))
    if not task.success(app, json.loads(out[-1]["messages"][-1]["content"])["action"]):
        raise RuntimeError("oracle failed while generating data: " + family)
    return out


def generate(n, seed=0, families=U.TRAIN_FAMILIES, split="train"):
    rng = random.Random(seed)
    rows, seen = [], set()
    k = 0
    while len(rows) < n:
        fam = families[k % len(families)]
        k += 1
        for line in episode_lines(rng, fam, split):
            key = line["messages"][1]["content"] + "\x00" + line["messages"][2]["content"]
            if key in seen:
                continue
            seen.add(key)
            rows.append(line)
    rng.shuffle(rows)
    return rows[:n]


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--n", type=int, default=6000)
    ap.add_argument("--seed", type=int, default=7)
    ap.add_argument("--out", default="data/synthetic.jsonl")
    a = ap.parse_args(argv)
    rows = generate(a.n, a.seed)
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with open(a.out, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    acts = {}
    for r in rows:
        a_ = json.loads(r["messages"][2]["content"])["action"]
        acts[a_] = acts.get(a_, 0) + 1
    print("wrote %d lines to %s; actions: %s" % (len(rows), a.out, acts))


if __name__ == "__main__":
    main()
