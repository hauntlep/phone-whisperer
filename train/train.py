"""Training for Phone Whisperer's on-device planner.

Round 1 ("starter round"): LoRA SFT on synthetic data from gen_data.py.
Round 2 (optional): the phone's exported logs (phone_whisperer_runs.jsonl).
  Lines with reward > 0 are trained with reward-weighted SFT; if there are also
  lines with reward < 0, an extra KTO pass uses them as "undesirable" examples.
Loss is only on the assistant's JSON (plus the <|im_end|> stop token).

    python train.py sft   --base Qwen/Qwen2.5-0.5B-Instruct --data data/synthetic.jsonl --out runs/r1
    python train.py sft   --base runs/r1/merged --data phone_whisperer_runs.jsonl --out runs/r2 --min-reward 0
    python train.py kto   --base runs/r2/merged --data phone_whisperer_runs.jsonl --out runs/r2kto
(each run writes <out>/adapter and <out>/merged)
"""
import argparse
import json
import math
import os
import random

import pw_format as P

LORA_TARGETS = ["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"]


def load_rows(paths, min_reward=None, max_reward=None):
    rows = []
    for p in paths if isinstance(paths, (list, tuple)) else [paths]:
        with open(p, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                m = r.get("messages")
                if not m or len(m) < 3 or m[-1].get("role") != "assistant":
                    continue
                rw = float(r.get("reward", 1.0))
                if min_reward is not None and not rw > min_reward:
                    continue
                if max_reward is not None and not rw < max_reward:
                    continue
                rows.append(r)
    return rows


def prompt_text(messages):
    """Everything before the assistant's answer, exactly as the phone builds it."""
    s = ""
    for m in messages[:-1]:
        s += P.IM_START + m["role"] + "\n" + m["content"] + P.IM_END + "\n"
    return s + P.IM_START + "assistant\n"


def encode(tok, rows, max_len=2048, weight_fn=None):
    out, dropped = [], 0
    for r in rows:
        p = tok(prompt_text(r["messages"]), add_special_tokens=False)["input_ids"]
        c = tok(r["messages"][-1]["content"] + P.IM_END, add_special_tokens=False)["input_ids"]
        if len(p) + len(c) > max_len:
            dropped += 1
            continue
        w = weight_fn(r) if weight_fn else 1.0
        out.append({"ids": p + c, "n_c": len(c), "weight": float(w)})
    return out, dropped


class LeftPadCollator:
    """Left padding so every answer sits at the end; the loss then only needs the last K logits."""

    def __init__(self, pad_id):
        self.pad = pad_id

    def __call__(self, feats):
        import torch
        L = max(len(f["ids"]) for f in feats)
        K = max(f["n_c"] for f in feats) + 1
        ids = torch.full((len(feats), L), self.pad, dtype=torch.long)
        att = torch.zeros((len(feats), L), dtype=torch.long)
        lab = torch.full((len(feats), K - 1), -100, dtype=torch.long)
        for b, f in enumerate(feats):
            n = len(f["ids"])
            ids[b, L - n:] = torch.tensor(f["ids"])
            att[b, L - n:] = 1
            lab[b, K - 1 - f["n_c"]:] = torch.tensor(f["ids"][n - f["n_c"]:])
        pos = (att.cumsum(-1) - 1).clamp(min=0)
        return {"input_ids": ids, "attention_mask": att, "position_ids": pos, "labels": lab,
                "keep": torch.tensor(K), "weight": torch.tensor([f["weight"] for f in feats], dtype=torch.float32)}


def _trainer_cls():
    import torch
    from transformers import Trainer

    class WeightedTrainer(Trainer):
        def compute_loss(self, model, inputs, return_outputs=False, num_items_in_batch=None):
            labels, w, K = inputs.pop("labels"), inputs.pop("weight"), int(inputs.pop("keep"))
            out = model(**inputs, logits_to_keep=K)
            logits = out.logits[:, :-1, :].float()
            ce = torch.nn.functional.cross_entropy(logits.reshape(-1, logits.shape[-1]), labels.reshape(-1),
                                                   ignore_index=-100, reduction="none").view(labels.shape)
            mask = (labels != -100).float()
            per_seq = (ce * mask).sum(1) / mask.sum(1).clamp(min=1)
            loss = (per_seq * w.to(per_seq.device)).mean()
            return (loss, out) if return_outputs else loss

    return WeightedTrainer


def load_base(base, device=None, train=True):
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer
    cuda = torch.cuda.is_available()
    tok = AutoTokenizer.from_pretrained(base)
    if tok.pad_token is None:
        tok.pad_token = P.ENDOFTEXT
    # T4 has no bf16: base weights in fp16 on GPU, LoRA weights stay fp32 (peft does that) + fp16 autocast.
    model = AutoModelForCausalLM.from_pretrained(base, dtype=torch.float16 if cuda else torch.float32)
    if cuda:
        model.to("cuda")
    return model, tok


def sft(base, data, out, epochs=1.0, max_steps=-1, lr=2e-4, batch_size=4, grad_accum=4, max_len=2048, lora_r=16,
        lora_alpha=32, min_reward=None, limit=None, seed=0, model=None, tok=None, log_steps=10, grad_ckpt=None,
        weight_by_reward=True):
    """LoRA SFT. Rows with reward <= min_reward are skipped; loss is weighted by reward (clipped to 0..1)."""
    import torch
    from peft import LoraConfig, get_peft_model
    from transformers import TrainingArguments
    rows = load_rows(data, min_reward=min_reward)
    random.Random(seed).shuffle(rows)
    if limit:
        rows = rows[:limit]
    if model is None:
        model, tok = load_base(base)
    wfn = (lambda r: min(1.0, max(0.05, float(r.get("reward", 1.0))))) if weight_by_reward else None
    feats, dropped = encode(tok, rows, max_len, wfn)
    print("training rows: %d (dropped %d longer than %d tokens)" % (len(feats), dropped, max_len))
    if not feats:
        raise SystemExit("no training rows")
    cuda = torch.cuda.is_available()
    if grad_ckpt is None:
        grad_ckpt = cuda
    model.config.use_cache = False
    if grad_ckpt:
        model.gradient_checkpointing_enable(gradient_checkpointing_kwargs={"use_reentrant": False})
        model.enable_input_require_grads()
    if lora_r and lora_r > 0:
        cfg = LoraConfig(r=lora_r, lora_alpha=lora_alpha, lora_dropout=0.05, target_modules=LORA_TARGETS,
                         task_type="CAUSAL_LM")
        model = get_peft_model(model, cfg)
        model.print_trainable_parameters()
    elif cuda:
        model.float()   # full fine-tune (lora_r=0): fp32 master weights
    args = TrainingArguments(output_dir=os.path.join(out, "ckpt"), per_device_train_batch_size=batch_size,
                             gradient_accumulation_steps=grad_accum, learning_rate=lr, num_train_epochs=epochs,
                             max_steps=max_steps, lr_scheduler_type="cosine", warmup_steps=0.03, weight_decay=0.0,
                             logging_steps=log_steps, save_strategy="no", report_to="none", fp16=cuda,
                             remove_unused_columns=False, dataloader_num_workers=0, seed=seed,
                             use_cpu=not cuda)
    tr = _trainer_cls()(model=model, args=args, train_dataset=feats, data_collator=LeftPadCollator(tok.pad_token_id))
    tr.train()
    model.config.use_cache = True
    save(model, tok, out)
    return model, tok


def save(peft_model, tok, out):
    """Write <out>/adapter (LoRA only) and <out>/merged (full model, ready for bench/export)."""
    import torch
    os.makedirs(out, exist_ok=True)
    if hasattr(peft_model, "merge_and_unload"):
        peft_model.save_pretrained(os.path.join(out, "adapter"))
        merged = peft_model.merge_and_unload()
    else:
        merged = peft_model   # full fine-tune, nothing to merge
    if hasattr(merged, "gradient_checkpointing_disable"):
        merged.gradient_checkpointing_disable()
    merged.config.use_cache = True
    merged.save_pretrained(os.path.join(out, "merged"))
    tok.save_pretrained(os.path.join(out, "merged"))
    print("saved", os.path.join(out, "merged"))
    return merged


def kto(base, data, out, max_steps=-1, epochs=1.0, lr=5e-5, batch_size=4, grad_accum=2, max_len=2048, lora_r=16,
        seed=0, model=None, tok=None):
    """Optional: KTO on the phone's logs, liked = reward > 0, disliked = reward < 0. Skips if one side is empty."""
    import torch
    try:
        from datasets import Dataset
        from peft import LoraConfig
        from trl import KTOConfig, KTOTrainer
    except Exception as e:  # noqa
        print("KTO skipped (trl not usable here: %s)" % e)
        return None
    good = load_rows(data, min_reward=0.0)
    bad = load_rows(data, max_reward=0.0)
    if not good or not bad:
        print("KTO skipped: need both liked (reward>0: %d) and disliked (reward<0: %d) lines" % (len(good), len(bad)))
        return None
    recs = []
    for r, lab in [(x, True) for x in good] + [(x, False) for x in bad]:
        m = r["messages"]
        recs.append({"prompt": prompt_text(m), "completion": m[-1]["content"] + P.IM_END, "label": lab})
    random.Random(seed).shuffle(recs)
    if model is None:
        model, tok = load_base(base)
    cuda = torch.cuda.is_available()
    n_good, n_bad = len(good), len(bad)
    args = KTOConfig(output_dir=os.path.join(out, "ckpt"), per_device_train_batch_size=batch_size,
                     gradient_accumulation_steps=grad_accum, learning_rate=lr, num_train_epochs=epochs,
                     max_steps=max_steps, logging_steps=10, save_strategy="no", report_to="none", fp16=cuda,
                     max_length=max_len, beta=0.1, use_cpu=not cuda, remove_unused_columns=False,
                     desirable_weight=1.0, undesirable_weight=max(1.0, n_good / max(1, n_bad)) if n_good > n_bad else 1.0)
    try:
        tr = KTOTrainer(model=model, args=args, train_dataset=Dataset.from_list(recs), processing_class=tok,
                        peft_config=LoraConfig(r=lora_r, lora_alpha=2 * lora_r, lora_dropout=0.05,
                                               target_modules=LORA_TARGETS, task_type="CAUSAL_LM"))
        tr.train()
    except Exception as e:  # keep the notebook going; round 2 SFT result is still saved
        print("KTO failed, skipping it: %r" % (e,))
        return None
    return save(tr.model, tok, out)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["sft", "kto"])
    ap.add_argument("--base", required=True)
    ap.add_argument("--data", required=True, nargs="+")
    ap.add_argument("--out", required=True)
    ap.add_argument("--epochs", type=float, default=1.0)
    ap.add_argument("--max-steps", type=int, default=-1)
    ap.add_argument("--lr", type=float, default=None)
    ap.add_argument("--batch-size", type=int, default=4)
    ap.add_argument("--grad-accum", type=int, default=4)
    ap.add_argument("--max-len", type=int, default=2048)
    ap.add_argument("--lora-r", type=int, default=16, help="0 = full fine-tune instead of LoRA")
    ap.add_argument("--min-reward", type=float, default=None, help="only use lines with reward above this")
    ap.add_argument("--limit", type=int, default=None)
    a = ap.parse_args(argv)
    if a.cmd == "sft":
        sft(a.base, a.data, a.out, a.epochs, a.max_steps, a.lr or 2e-4, a.batch_size, a.grad_accum, a.max_len,
            a.lora_r, min_reward=a.min_reward, limit=a.limit)
    else:
        kto(a.base, a.data, a.out, a.max_steps, a.epochs, a.lr or 5e-5, a.batch_size, a.grad_accum, a.max_len, a.lora_r)


if __name__ == "__main__":
    main()
