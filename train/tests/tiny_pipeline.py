"""End-to-end CPU test with a TINY random Qwen2 model and a small trained byte-level BPE tokenizer.

Runs: data -> tokenizer -> tiny model -> bench (oracle, random, base) -> short SFT -> bench ->
round-2 (reward-weighted SFT + KTO on fake phone logs) -> ONNX export -> int4 quantize ->
onnxruntime greedy generation with KV cache. Writes Java-side fixtures to OUT/tiny/.

    python tests/tiny_pipeline.py /tmp/pwtest
"""
import json
import os
os.environ.setdefault("HF_HUB_OFFLINE", "1")
import random
import sys
import time

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, HERE)

import numpy as np  # noqa: E402
import torch  # noqa: E402

import bench  # noqa: E402
import gen_data  # noqa: E402
import pw_format as P  # noqa: E402
import train  # noqa: E402

QWEN_PAT = r"""(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\r\n\p{L}\p{N}]?\p{L}+|\p{N}| ?[^\s\p{L}\p{N}]+[\r\n]*|\s*[\r\n]+|\s+(?!\S)|\s+"""

EXTRA_TEXT = ["Héllo wörld — naïve café, Zoë & Müller.", "日本語のテキスト、中文字符，한국어 문장.", "Emoji 🎉🙂👍🏽❤️‍🔥 ✨",
              "Numbers 12345 3.14159 -42 1,000,000 2026-12-17 10:45pm", "I'm, you're, they've, we'll, he'd, it's, can't",
              "Tabs\tand\nnewlines\r\n  indented", "C'est la vie! ¿Qué tal? Привет, мир."]


def make_tokenizer(corpus, out_dir, vocab=4000):
    from tokenizers import AddedToken, Regex, Tokenizer, decoders, models, normalizers, pre_tokenizers, processors, trainers
    from transformers import PreTrainedTokenizerFast
    tk = Tokenizer(models.BPE(unk_token=None, fuse_unk=False, byte_fallback=False))
    tk.normalizer = normalizers.NFC()
    tk.pre_tokenizer = pre_tokenizers.Sequence([
        pre_tokenizers.Split(Regex(QWEN_PAT), behavior="isolated", invert=False),
        pre_tokenizers.ByteLevel(add_prefix_space=False, trim_offsets=False, use_regex=False)])
    tk.decoder = decoders.ByteLevel(add_prefix_space=False, trim_offsets=False, use_regex=False)
    tk.post_processor = processors.ByteLevel(add_prefix_space=False, trim_offsets=False, use_regex=False)
    tr = trainers.BpeTrainer(vocab_size=vocab, min_frequency=2, special_tokens=[],
                             initial_alphabet=pre_tokenizers.ByteLevel.alphabet(), show_progress=False)
    tk.train_from_iterator(corpus, tr)
    tk.add_special_tokens([AddedToken(t, special=True, normalized=False) for t in (P.ENDOFTEXT, P.IM_START, P.IM_END)])
    hf = PreTrainedTokenizerFast(tokenizer_object=tk, eos_token=P.IM_END, pad_token=P.ENDOFTEXT,
                                 chat_template=P.CHAT_TEMPLATE)
    hf.save_pretrained(out_dir)
    return hf


def make_tiny_model(tok, out_dir):
    from transformers import AutoModelForCausalLM, Qwen2Config
    torch.manual_seed(0)
    cfg = Qwen2Config(vocab_size=len(tok), hidden_size=64, intermediate_size=128, num_hidden_layers=2,
                      num_attention_heads=4, num_key_value_heads=2, max_position_embeddings=8192,
                      rope_theta=1000000.0, rms_norm_eps=1e-6, tie_word_embeddings=True,
                      eos_token_id=tok.convert_tokens_to_ids(P.IM_END), pad_token_id=tok.convert_tokens_to_ids(P.ENDOFTEXT),
                      bos_token_id=None)
    m = AutoModelForCausalLM.from_config(cfg)
    m.save_pretrained(out_dir)
    tok.save_pretrained(out_dir)
    return out_dir


def bench_model(path, n, bs=16, label=""):
    pol = bench.HFPolicy(path, batch_size=bs, max_new_tokens=48)
    t = time.time()
    res, _ = bench.run_bench(pol, bench.make_episodes(n, 99), log=None)
    s = bench.summarize(res)
    print(bench.table(s, "%s (%.0fs)" % (label or path, time.time() - t)))
    return s


def main(out):
    os.makedirs(out, exist_ok=True)
    tiny = os.path.join(out, "tiny")
    os.makedirs(tiny, exist_ok=True)
    report = {}

    # 1. data
    rows = gen_data.generate(2500, seed=3)
    data = os.path.join(out, "synthetic.jsonl")
    with open(data, "w", encoding="utf-8") as f:
        for r in rows:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    # 2. tokenizer
    corpus = [P.chat_prompt(r["messages"][1]["content"]) + r["messages"][2]["content"] + P.IM_END for r in rows]
    corpus += EXTRA_TEXT * 20
    tok = make_tokenizer(corpus, os.path.join(out, "tok"))
    print("tokenizer vocab", len(tok))
    # 3. model
    base = make_tiny_model(tok, os.path.join(out, "tiny_base"))
    # 4. bench oracle / random / base
    eps = bench.make_episodes(60, 99)
    for name, pol in [("oracle", bench.OraclePolicy()), ("random", bench.RandomPolicy(0))]:
        res, _ = bench.run_bench(pol, eps, log=None)
        report[name] = bench.summarize(res)
        print(bench.table(report[name], name))
    report["tiny_base"] = bench_model(base, 30, label="tiny base")
    # 5. SFT round 1
    # tiny random model: full fine-tune (lora_r=0) so it can actually learn something; real runs use LoRA
    train.sft(base, data, os.path.join(out, "r1"), max_steps=int(os.environ.get("TINY_STEPS", "1500")), lr=3e-3,
              batch_size=8, grad_accum=1, lora_r=0, log_steps=250)
    report["tiny_r1"] = bench_model(os.path.join(out, "r1", "merged"), 30, label="tiny after SFT")
    print(bench.compare_table(report["tiny_base"], report["tiny_r1"]))
    # 6. round 2 on fake phone logs
    logs = os.path.join(out, "phone_whisperer_runs.jsonl")
    rng = random.Random(1)
    with open(logs, "w", encoding="utf-8") as f:
        for r in rows[:120]:
            r2 = dict(r, source=rng.choice(["agent", "teach", "shortcut"]))
            if rng.random() < 0.3:
                r2 = dict(r2, reward=-1.0, source="agent",
                          messages=r["messages"][:2] + [{"role": "assistant", "content": P.action("back")}])
            else:
                r2["reward"] = rng.choice([1.0, 0.5])
            f.write(json.dumps(r2, ensure_ascii=False) + "\n")
    train.sft(os.path.join(out, "r1", "merged"), logs, os.path.join(out, "r2"), max_steps=10, lr=1e-3, batch_size=4,
              grad_accum=1, min_reward=0.0, log_steps=5)   # LoRA path (r=16) exercised here
    k = train.kto(os.path.join(out, "r2", "merged"), logs, os.path.join(out, "r2kto"), max_steps=6, batch_size=4,
                  grad_accum=1)
    report["kto_ran"] = k is not None
    # 7. export (fp32 for a parity check, then int4)
    import export_onnx
    final_model = os.path.join(out, "r1", "merged")
    export_onnx.export(final_model, os.path.join(out, "onnx_fp32"), quantize=False)
    export_onnx.export(final_model, tiny, quantize=True)
    import onnx_runner
    from transformers import AutoModelForCausalLM, AutoTokenizer
    hf = AutoModelForCausalLM.from_pretrained(final_model, dtype=torch.float32).eval()
    htok = AutoTokenizer.from_pretrained(final_model)
    ep = bench.make_episodes(1, 5)[0]
    run = bench.Run(ep, True)
    prompt = P.chat_prompt(run.user_text())
    ids = htok(prompt, add_special_tokens=False)["input_ids"]
    with torch.no_grad():
        g = hf.generate(torch.tensor([ids]), attention_mask=torch.ones(1, len(ids), dtype=torch.long), max_new_tokens=10,
                        min_new_tokens=10, do_sample=False, eos_token_id=None, pad_token_id=htok.pad_token_id)
    hf_next = g[0, len(ids):].tolist()
    gen32 = onnx_runner.OrtGenerator(os.path.join(out, "onnx_fp32"))
    gen4 = onnx_runner.OrtGenerator(tiny)
    gen32.eos = gen4.eos = []      # force exactly 10 tokens for the fixture
    assert gen4.encode(prompt) == ids, "tokenizer.json and HF tokenizer disagree"
    o32 = gen32.generate_ids(ids, 10)
    o4 = gen4.generate_ids(ids, 10)
    print("HF greedy   :", hf_next)
    print("ORT fp32 KV :", o32)
    print("ORT int4 KV :", o4)
    report["fp32_matches_hf"] = o32 == hf_next
    # logits check of the first step, int4 vs fp32
    feed = {i.name: np.zeros((1, gen4.kv_heads, 0, gen4.head_dim), np.float32) for i in gen4.sess.get_inputs()
            if i.name.startswith("past")}
    feed.update(input_ids=np.array([ids], np.int64), attention_mask=np.ones((1, len(ids)), np.int64),
                position_ids=np.arange(len(ids), dtype=np.int64)[None])
    l4 = gen4.sess.run(["logits"], feed)[0][0, -1]
    l32 = gen32.sess.run(["logits"], feed)[0][0, -1]
    with open(os.path.join(tiny, "gen_case.json"), "w", encoding="utf-8") as f:
        json.dump({"note": "greedy, KV cache, first call = whole prompt with empty past (shape [1,%d,0,%d]), then 1 token "
                           "per call; attention_mask = ones(past+new); position_ids = past..past+new-1. "
                           "No stop token applied for these 10." % (gen4.kv_heads, gen4.head_dim),
                   "prompt_text": prompt, "prompt_ids": ids, "next_ids": o4,
                   "first_step_last_logits_top5": [[int(i), float(l4[i])] for i in np.argsort(-l4)[:5]],
                   "fp32_model_next_ids": o32}, f, ensure_ascii=False, indent=1)
    report["int4_vs_fp32_max_logit_diff_first_step"] = float(np.abs(l4 - l32).max())
    # 8. tokenizer cases
    strs = [prompt, P.SYSTEM, run.user_text(), P.IM_START + "user\nhi" + P.IM_END + "\n" + P.IM_START + "assistant\n",
            '{"action":"tap","id":12,"risky":true}', '{"action":"type","id":3,"text":"I\'m running 10 min late 🏃"}',
            "Hello, world!", "  leading spaces and trailing   ", "line1\nline2\r\nline3\n\n\nend", "tabs\there\t\tx",
            "Zoë Müller · ¿Qué tal? · 7mo", "日本語のテキスト 中文 한국어", "emoji 🎉🙂👍🏽❤️‍🔥 mixed✨text",
            "Numbers: 0 7 42 123 4567 89012 3.14 -2.5e10 1,000", "I'm you're they've we'll he'd it's CAN'T Don't",
            "Cancel subscription · $9.99/mo · renews Jan 3, 2027", "e\u0301 (decomposed é) and \u00e9 composed",
            "<|endoftext|>", "<|im_start|><|im_end|>", "a" * 50 + " " + "ab" * 20, "",
            "Привет, мир! C'est la vie.", "x = {\"a\": [1, 2, 3]} // comment"]
    cases = [{"text": s, "ids": gen4.encode(s), "hf_ids": htok(s, add_special_tokens=False)["input_ids"]} for s in strs]
    for c in cases:
        assert c["ids"] == c["hf_ids"], c["text"]
        del c["hf_ids"]
    with open(os.path.join(tiny, "tok_cases.json"), "w", encoding="utf-8") as f:
        json.dump({"note": "ids from tokenizer.json with add_special_tokens=False; special tokens inside text are "
                           "matched as added tokens; text is NFC-normalized first", "cases": cases},
                  f, ensure_ascii=False, indent=1)
    info = json.load(open(os.path.join(tiny, "model_info.json")))
    report["export"] = info
    for k in ("synthetic.jsonl",):
        pass
    with open(os.path.join(out, "report.json"), "w") as f:
        json.dump(report, f, indent=1, ensure_ascii=False)
    print(json.dumps({k: report[k] for k in ("fp32_matches_hf", "kto_ran", "int4_vs_fp32_max_logit_diff_first_step")}))
    print("inputs:", [i[0] for i in info["inputs"]])
    print("outputs:", [o[0] for o in info["outputs"]])
    print("model.onnx MB:", info["file_mb"], "tokenizer.json bytes:", os.path.getsize(os.path.join(tiny, "tokenizer.json")))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "/tmp/pwtest")
