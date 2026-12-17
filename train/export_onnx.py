"""Export a (merged) Qwen2 / Qwen2.5 model to one ONNX file for the phone, then 4-bit quantize it.

Graph inputs : input_ids [1,S] int64, attention_mask [1,P+S] int64, position_ids [1,S] int64,
               past_key_values.{i}.key / .value [1, kv_heads, P, head_dim] float32
Graph outputs: logits [1,S,vocab] float32, present.{i}.key / .value [1, kv_heads, P+S, head_dim] float32
(the same names optimum's "text-generation-with-past" export uses). First call: P = 0.

Why our own exporter: optimum's ONNX exporter now lives in optimum-onnx, which pins
transformers < 4.58. This file re-implements Qwen2's forward pass in ~100 lines of
plain torch (checked against transformers' logits before export), so it keeps
working when transformers changes its cache classes.

    python export_onnx.py --model runs/r1/merged --out export/        # -> export/model.onnx + tokenizer.json
"""
import argparse
import json
import os
import shutil

import numpy as np
import torch
from torch import nn


def _rope_theta(cfg):
    rp = getattr(cfg, "rope_parameters", None) or {}
    rs = getattr(cfg, "rope_scaling", None) or {}
    kind = rp.get("rope_type") or rs.get("rope_type") or rs.get("type") or "default"
    if kind not in ("default", None):
        raise ValueError("rope scaling %r not supported by this exporter" % kind)
    return float(rp.get("rope_theta") or getattr(cfg, "rope_theta", None) or 10000.0)


class Qwen2Export(nn.Module):
    def __init__(self, hf):
        super().__init__()
        cfg = hf.config
        self.L = cfg.num_hidden_layers
        self.H = cfg.num_attention_heads
        self.KV = cfg.num_key_value_heads
        self.D = getattr(cfg, "head_dim", None) or cfg.hidden_size // cfg.num_attention_heads
        self.eps = cfg.rms_norm_eps
        m = hf.model
        f = lambda t: nn.Parameter(t.detach().float(), requires_grad=False)   # no copy when already fp32
        self.embed = f(m.embed_tokens.weight)
        self.lm_head = f(hf.lm_head.weight.t())      # own copy (also when tied) so it quantizes as a MatMul
        self.norm = f(m.norm.weight)
        inv = 1.0 / (_rope_theta(cfg) ** (torch.arange(0, self.D, 2, dtype=torch.float32) / self.D))
        self.register_buffer("inv_freq", inv, persistent=False)
        self.layers = nn.ModuleList()
        for ly in m.layers:
            a, mlp = ly.self_attn, ly.mlp
            p = nn.Module()
            p.ln1, p.ln2 = f(ly.input_layernorm.weight), f(ly.post_attention_layernorm.weight)
            p.wq, p.bq = f(a.q_proj.weight.t()), f(a.q_proj.bias)
            p.wk, p.bk = f(a.k_proj.weight.t()), f(a.k_proj.bias)
            p.wv, p.bv = f(a.v_proj.weight.t()), f(a.v_proj.bias)
            p.wo = f(a.o_proj.weight.t())
            p.wg, p.wu, p.wd = f(mlp.gate_proj.weight.t()), f(mlp.up_proj.weight.t()), f(mlp.down_proj.weight.t())
            self.layers.append(p)

    def rms(self, x, w):
        return x * torch.rsqrt(x.pow(2).mean(-1, keepdim=True) + self.eps) * w

    @staticmethod
    def rot(x):
        h = x.shape[-1] // 2
        return torch.cat([-x[..., h:], x[..., :h]], dim=-1)

    def forward(self, input_ids, attention_mask, position_ids, *past):
        B, S = input_ids.shape
        x = self.embed[input_ids]
        fr = position_ids.unsqueeze(-1).float() * self.inv_freq
        emb = torch.cat([fr, fr], dim=-1)
        cos, sin = emb.cos().unsqueeze(1), emb.sin().unsqueeze(1)          # [B,1,S,D]
        # causal + padding mask over all keys (past + new)
        kpos = torch.cumsum(torch.ones_like(attention_mask[0]), 0) - 1     # 0..T-1
        qpos = kpos[kpos.shape[0] - S:]
        allowed = (kpos.unsqueeze(0) <= qpos.unsqueeze(1)).unsqueeze(0).unsqueeze(0) & \
                  (attention_mask[:, None, None, :] > 0)
        bias = torch.where(allowed, torch.zeros((), dtype=torch.float32), torch.full((), -1e9, dtype=torch.float32))
        rep = self.H // self.KV
        presents = []
        for i, p in enumerate(self.layers):
            h = self.rms(x, p.ln1)
            q = (h @ p.wq + p.bq).view(B, S, self.H, self.D).transpose(1, 2)
            k = (h @ p.wk + p.bk).view(B, S, self.KV, self.D).transpose(1, 2)
            v = (h @ p.wv + p.bv).view(B, S, self.KV, self.D).transpose(1, 2)
            q = q * cos + self.rot(q) * sin
            k = k * cos + self.rot(k) * sin
            k = torch.cat([past[2 * i], k], dim=2)
            v = torch.cat([past[2 * i + 1], v], dim=2)
            presents += [k, v]
            Tk = k.shape[2]
            kk = k.unsqueeze(2).expand(B, self.KV, rep, Tk, self.D).reshape(B, self.H, Tk, self.D)
            vv = v.unsqueeze(2).expand(B, self.KV, rep, Tk, self.D).reshape(B, self.H, Tk, self.D)
            att = torch.softmax((q @ kk.transpose(-1, -2)) * (self.D ** -0.5) + bias, dim=-1)
            o = (att @ vv).transpose(1, 2).reshape(B, S, self.H * self.D)
            x = x + o @ p.wo
            h = self.rms(x, p.ln2)
            x = x + (nn.functional.silu(h @ p.wg) * (h @ p.wu)) @ p.wd
        logits = self.rms(x, self.norm) @ self.lm_head
        return (logits, *presents)


def io_names(L):
    ins = ["input_ids", "attention_mask", "position_ids"]
    outs = ["logits"]
    for i in range(L):
        ins += ["past_key_values.%d.key" % i, "past_key_values.%d.value" % i]
        outs += ["present.%d.key" % i, "present.%d.value" % i]
    return ins, outs


@torch.no_grad()
def check_against_hf(hf, ex, n_tokens=12, past_len=5):
    """Our forward == transformers' forward (with and without past)."""
    g = torch.Generator().manual_seed(0)
    ids = torch.randint(0, hf.config.vocab_size, (1, n_tokens), generator=g)
    ref = hf(input_ids=ids).logits.float()
    empty = [torch.zeros(1, ex.KV, 0, ex.D) for _ in range(2 * ex.L)]
    out = ex(ids, torch.ones_like(ids), torch.arange(n_tokens)[None], *empty)
    d1 = (out[0] - ref).abs().max().item()
    a, b = ids[:, :past_len], ids[:, past_len:]
    o1 = ex(a, torch.ones_like(a), torch.arange(past_len)[None], *empty)
    o2 = ex(b, torch.ones(1, n_tokens, dtype=torch.long), torch.arange(past_len, n_tokens)[None], *o1[1:])
    d2 = (o2[0] - ref[:, past_len:]).abs().max().item()
    scale = ref.abs().max().item()
    return d1, d2, scale


def export(model_dir, out_dir, opset=18, quantize=True, quant_embed=True, block_size=32, check=True):
    from transformers import AutoModelForCausalLM, AutoTokenizer
    os.makedirs(out_dir, exist_ok=True)
    hf = AutoModelForCausalLM.from_pretrained(model_dir, dtype=torch.float32).eval()
    ex = Qwen2Export(hf).eval()
    if check:
        d1, d2, sc = check_against_hf(hf, ex)
        print("export check vs transformers: max |diff| %.2e (no past), %.2e (with past), logits scale %.2f" % (d1, d2, sc))
        if d1 > 1e-3 * max(1.0, sc) or d2 > 1e-3 * max(1.0, sc):
            raise RuntimeError("exporter does not match transformers")
    L = ex.L
    ins, outs = io_names(L)
    S, Pn = 3, 4
    args = (torch.ones(1, S, dtype=torch.long), torch.ones(1, Pn + S, dtype=torch.long),
            torch.arange(Pn, Pn + S)[None]) + tuple(torch.zeros(1, ex.KV, Pn, ex.D) for _ in range(2 * L))
    dyn = {"input_ids": {0: "batch", 1: "seq"}, "attention_mask": {0: "batch", 1: "total"},
           "position_ids": {0: "batch", 1: "seq"}, "logits": {0: "batch", 1: "seq"}}
    for i in range(L):
        for kv in ("key", "value"):
            dyn["past_key_values.%d.%s" % (i, kv)] = {0: "batch", 2: "past"}
            dyn["present.%d.%s" % (i, kv)] = {0: "batch", 2: "total"}
    tmp = os.path.join(out_dir, "fp32")
    os.makedirs(tmp, exist_ok=True)
    fp32_path = os.path.join(tmp, "model_fp32.onnx")
    nparams = sum(p.numel() for p in ex.parameters())
    big = nparams * 4 > 1.8e9
    with torch.no_grad():
        torch.onnx.export(ex, args, fp32_path, input_names=ins, output_names=outs, dynamic_axes=dyn,
                          opset_version=opset, do_constant_folding=True, dynamo=False)
    del hf
    import onnx
    final = os.path.join(out_dir, "model.onnx")
    if quantize:
        from onnxruntime.quantization.matmul_nbits_quantizer import MatMulNBitsQuantizer
        m = onnx.load(fp32_path, load_external_data=True)
        # The quantizer raises the opset to 21 (int4 types). We export at opset 18, where ReduceMean etc.
        # already have their current form; 18 -> 21 only adds types, so no conversion pass is needed
        # (onnx's version converter can't handle >2GB models anyway).
        kw = dict(block_size=block_size, is_symmetric=True, accuracy_level=4)
        if quant_embed:
            kw.update(op_types_to_quantize=("MatMul", "Gather"), quant_axes=(("MatMul", 0), ("Gather", 1)))
        q = MatMulNBitsQuantizer(m, **kw)
        q.process()
        qm = q.model.model
        size = sum(len(t.raw_data) for t in qm.graph.initializer)
        if os.path.exists(final):
            os.remove(final)
        if size < 1.9e9:
            onnx.save_model(qm, final)
        else:
            onnx.save_model(qm, final, save_as_external_data=True, all_tensors_to_one_file=True, location="model.onnx.data")
            print("WARNING: model is over 2GB, weights saved next to it in model.onnx.data")
    else:
        m = onnx.load(fp32_path, load_external_data=True)
        if big:
            onnx.save_model(m, final, save_as_external_data=True, all_tensors_to_one_file=True, location="model.onnx.data")
        else:
            onnx.save_model(m, final)
    shutil.rmtree(tmp, ignore_errors=True)
    tok = AutoTokenizer.from_pretrained(model_dir)
    tok.save_pretrained(os.path.join(out_dir, "hf_tokenizer"))
    shutil.copy(os.path.join(out_dir, "hf_tokenizer", "tokenizer.json"), os.path.join(out_dir, "tokenizer.json"))
    info = describe(final)
    info.update(num_layers=L, num_kv_heads=ex.KV, head_dim=ex.D, vocab_size=int(ex.embed.shape[0]),
                eos_token_ids=[i for i in (tok.convert_tokens_to_ids("<|im_end|>"), tok.convert_tokens_to_ids("<|endoftext|>")) if i is not None],
                quantized="int4 block %d symmetric" % block_size if quantize else "none")
    with open(os.path.join(out_dir, "model_info.json"), "w") as f:
        json.dump(info, f, indent=1)
    print("wrote", final, "(%.1f MB)" % (os.path.getsize(final) / 1e6))
    return final


def describe(path):
    import onnxruntime as ort
    s = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    return {"inputs": [[i.name, i.type, i.shape] for i in s.get_inputs()],
            "outputs": [[o.name, o.type, o.shape] for o in s.get_outputs()],
            "file_mb": round(os.path.getsize(path) / 1e6, 2)}


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--model", required=True, help="merged HF model folder (or hub id)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--no-quantize", action="store_true")
    ap.add_argument("--no-quant-embed", action="store_true", help="keep the token embedding in fp32 (bigger file)")
    ap.add_argument("--block-size", type=int, default=32)
    a = ap.parse_args(argv)
    export(a.model, a.out, quantize=not a.no_quantize, quant_embed=not a.no_quant_embed, block_size=a.block_size)


if __name__ == "__main__":
    main()
