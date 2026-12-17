"""Run the exported model.onnx the way the phone does: tokenizer.json + greedy decoding with a KV cache."""
import json
import os

import numpy as np


class OrtGenerator:
    def __init__(self, model_dir, threads=None):
        import onnxruntime as ort
        from tokenizers import Tokenizer
        so = ort.SessionOptions()
        if threads:
            so.intra_op_num_threads = threads
        self.sess = ort.InferenceSession(os.path.join(model_dir, "model.onnx"), so, providers=["CPUExecutionProvider"])
        self.tok = Tokenizer.from_file(os.path.join(model_dir, "tokenizer.json"))
        past = [i for i in self.sess.get_inputs() if i.name.startswith("past_key_values.")]
        self.n_layers = len(past) // 2
        self.kv_heads, self.head_dim = past[0].shape[1], past[0].shape[3]
        self.eos = [i for i in (self.tok.token_to_id("<|im_end|>"), self.tok.token_to_id("<|endoftext|>")) if i is not None]

    def encode(self, text):
        return self.tok.encode(text, add_special_tokens=False).ids

    def generate_ids(self, ids, max_new_tokens=64):
        """Greedy. First call feeds the whole prompt with an empty cache, then one token per call."""
        feed = {"past_key_values.%d.%s" % (i, kv): np.zeros((1, self.kv_heads, 0, self.head_dim), np.float32)
                for i in range(self.n_layers) for kv in ("key", "value")}
        cur = list(ids)
        total = 0
        out = []
        for _ in range(max_new_tokens):
            n = len(cur)
            feed["input_ids"] = np.array([cur], dtype=np.int64)
            feed["attention_mask"] = np.ones((1, total + n), dtype=np.int64)
            feed["position_ids"] = np.arange(total, total + n, dtype=np.int64)[None]
            res = self.sess.run(None, feed)
            total += n
            nxt = int(np.argmax(res[0][0, -1]))
            for i in range(self.n_layers):
                feed["past_key_values.%d.key" % i] = res[1 + 2 * i]
                feed["past_key_values.%d.value" % i] = res[2 + 2 * i]
            if nxt in self.eos:
                break
            out.append(nxt)
            cur = [nxt]
        return out

    def generate_text(self, prompt, max_new_tokens=64):
        return self.tok.decode(self.generate_ids(self.encode(prompt), max_new_tokens), skip_special_tokens=True)
