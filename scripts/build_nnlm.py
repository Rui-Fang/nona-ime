#!/usr/bin/env python3
"""
Compile MiniMind3 (Qwen3ForCausalLM, Apache-2.0) PyTorch checkpoint (`pretrain_768.pth`)
and `tokenizer.json` directly into Nona IME's zero-copy mmap quantized binary `base.nnlm`.

Zero PyTorch dependency: reads standard PyTorch ZIP checkpoints (`data.pkl` + raw FP16
storage files) using only Python stdlib + NumPy so CI builds stay fast and lightweight.

Binary format (`NNLM` v1, little-endian, 64-byte aligned sections):
  - Header (128 bytes): magic, version, arch dims, bos_id, flags, eps, rope_theta, section offsets
  - Character tokenizer (bit 2): CTOK, unk_id (u16), zero (u16), count (u32), (u32, u16) entries
  - BPE tokenizer: byte_to_id[256] (u16), num_merges (u32), merges[(u16, u16, u16)]
  - Tied embed_tokens/lm_head: [vocab_size, hidden_size] in Q8_0 (32 weights = f16 scale + 32 i8 = 34 B)
  - Layers 0..num_layers:
      input_layernorm [H] f32
      post_attention_layernorm [H] f32
      q_norm [head_dim] f32 (if has_qk_norm)
      k_norm [head_dim] f32 (if has_qk_norm)
      q_proj, k_proj, v_proj, o_proj, gate_proj, up_proj, down_proj in Q4_0
        (32 weights = f16 scale + 16 packed nibble bytes: lo nibble = weights 0..15 + 8, hi nibble = weights 16..31 + 8)
  - Final norm: [H] f32
"""
import io
import json
import os
import pickle
import struct
import argparse
import time
import zipfile
from collections import OrderedDict
import numpy as np


NNLM_MAGIC = b"NNLM"
NNLM_VERSION = 1
FLAG_HAS_QK_NORM = 1 << 0
FLAG_TIED_EMBED = 1 << 1
FLAG_CHAR_TOKENIZER = 1 << 2
GROUP_SIZE = 32


# --- Pure-stdlib PyTorch ZIP state_dict loader (zero torch import!) ---
class _StorageRef:
    __slots__ = ("dtype", "key", "size")

    def __init__(self, dtype, key, size):
        self.dtype = dtype
        self.key = key
        self.size = size


class _TensorRef:
    __slots__ = ("storage", "offset", "shape", "stride")

    def __init__(self, storage, offset, shape, stride):
        self.storage = storage
        self.offset = offset
        self.shape = tuple(shape)
        self.stride = tuple(stride)


_DTYPE_MAP = {
    "HalfStorage": np.float16,
    "FloatStorage": np.float32,
    "BFloat16Storage": np.uint16,
    "DoubleStorage": np.float64,
    "LongStorage": np.int64,
    "IntStorage": np.int32,
    "ByteStorage": np.uint8,
}


def _rebuild_tensor_v2(storage, storage_offset, size, stride, requires_grad, backward_hooks, metadata=None):
    return _TensorRef(storage, storage_offset, size, stride)


def _rebuild_tensor(storage, storage_offset, size, stride):
    return _TensorRef(storage, storage_offset, size, stride)


class _TorchStubUnpickler(pickle.Unpickler):
    def find_class(self, module, name):
        if module == "collections" and name == "OrderedDict":
            return OrderedDict
        if module == "torch._utils" and name == "_rebuild_tensor_v2":
            return _rebuild_tensor_v2
        if module == "torch._utils" and name == "_rebuild_tensor":
            return _rebuild_tensor
        if module == "torch" and name in _DTYPE_MAP:
            return _DTYPE_MAP[name]
        raise pickle.UnpicklingError(f"Unsupported pickle global: {module}.{name}")

    def persistent_load(self, saved_id):
        assert isinstance(saved_id, tuple) and saved_id[0] == "storage"
        _, dtype, key, _loc, size = saved_id[:5]
        return _StorageRef(dtype, str(key), int(size))


def load_pth_zip_numpy(pth_path: str) -> dict:
    """Load a PyTorch ZIP state_dict directly into numpy arrays without importing torch."""
    tensors = {}
    with zipfile.ZipFile(pth_path, "r") as zf:
        names = zf.namelist()
        pkl_name = next((n for n in names if n.endswith("/data.pkl") or n == "data.pkl"), None)
        if pkl_name is None:
            raise RuntimeError(f"Not a PyTorch ZIP checkpoint (no data.pkl): {pth_path}")
        prefix = pkl_name[:-len("data.pkl")]
        with zf.open(pkl_name, "r") as pf:
            raw_sd = _TorchStubUnpickler(pf).load()

        storage_cache = {}
        for k, ref in raw_sd.items():
            if not isinstance(ref, _TensorRef):
                continue
            st = ref.storage
            if st.key not in storage_cache:
                raw_bytes = zf.read(f"{prefix}data/{st.key}")
                arr = np.frombuffer(raw_bytes, dtype=st.dtype)
                if st.dtype == np.uint16:
                    # BFloat16 -> Float32 conversion
                    u32 = arr.astype(np.uint32) << 16
                    arr = u32.view(np.float32)
                storage_cache[st.key] = arr
            flat = storage_cache[st.key]
            numel = 1
            for d in ref.shape:
                numel *= d
            arr = flat[ref.offset:ref.offset + numel].reshape(ref.shape)
            tensors[k] = arr.astype(np.float32, copy=False)
    return tensors


# --- GPT-2 ByteLevel Unicode <-> raw byte mapping ---
def gpt2_bytes_to_unicode():
    bs = (
        list(range(ord("!"), ord("~") + 1))
        + list(range(ord("¡"), ord("¬") + 1))
        + list(range(ord("®"), ord("ÿ") + 1))
    )
    cs = bs[:]
    n = 0
    for b in range(256):
        if b not in bs:
            bs.append(b)
            cs.append(256 + n)
            n += 1
    return {b: chr(c) for b, c in zip(bs, cs)}


def build_char_tokenizer_blob(vocab: dict) -> bytes:
    """Pack Unicode scalars and token IDs in the order supplied by the exporter.

    >>> table = {"vocab_size": 6, "unk_id": 3, "char_to_id": {"的": 4, "A": 5}}
    >>> build_char_tokenizer_blob(table).hex()
    '43544f4b0300000002000000847600000400410000000500'
    """
    size = vocab["vocab_size"]
    unk = vocab["unk_id"]
    entries = vocab["char_to_id"]
    if not 0 <= unk < size <= 65536:
        raise ValueError("invalid unknown token or vocabulary size")
    blob = bytearray(struct.pack("<4sHHI", b"CTOK", unk, 0, len(entries)))
    for ch, token_id in entries.items():
        if len(ch) != 1 or 0xD800 <= ord(ch) <= 0xDFFF or not 0 <= token_id < size:
            raise ValueError(f"invalid character entry {ch!r}: {token_id}")
        blob.extend(struct.pack("<IH", ord(ch), token_id))
    return bytes(blob)


def build_tokenizer_blob(tj: dict) -> bytes:
    vocab = tj["model"]["vocab"]
    merges_raw = tj["model"]["merges"]
    b2u = gpt2_bytes_to_unicode()

    byte_to_id = [0] * 256
    for b in range(256):
        ch = b2u[b]
        if ch not in vocab:
            raise RuntimeError(f"Missing byte token for byte {b} ({repr(ch)}) in vocab")
        byte_to_id[b] = int(vocab[ch])

    merges = []
    for m in merges_raw:
        if isinstance(m, str):
            a, b = m.split(" ", 1)
        else:
            a, b = m[0], m[1]
        merged = a + b
        if a in vocab and b in vocab and merged in vocab:
            merges.append((int(vocab[a]), int(vocab[b]), int(vocab[merged])))

    buf = bytearray()
    for tid in byte_to_id:
        buf.extend(struct.pack("<H", tid))
    buf.extend(struct.pack("<I", len(merges)))
    for l_id, r_id, m_id in merges:
        buf.extend(struct.pack("<HHH", l_id, r_id, m_id))
    return bytes(buf)


def quantize_q8_0(w: np.ndarray) -> bytes:
    """Symmetric group-32 Q8_0: per block of 32 floats -> f16 scale (2B) + 32 int8 (32B) = 34B."""
    w = np.ascontiguousarray(w, dtype=np.float32)
    rows, cols = w.shape
    assert cols % GROUP_SIZE == 0, f"cols {cols} not multiple of {GROUP_SIZE}"
    nb = cols // GROUP_SIZE
    blocks = w.reshape(rows * nb, GROUP_SIZE)
    max_abs = np.max(np.abs(blocks), axis=1, keepdims=True)
    scales = np.where(max_abs > 1e-8, max_abs / 127.0, 1.0).astype(np.float16)
    scales_f32 = scales.astype(np.float32)
    q = np.clip(np.round(blocks / scales_f32), -127, 127).astype(np.int8)

    out = np.empty((rows * nb, 34), dtype=np.uint8)
    out[:, :2] = scales.view(np.uint8).reshape(-1, 2)
    out[:, 2:] = q.view(np.uint8)
    return out.tobytes()


def quantize_q4_0(w: np.ndarray) -> bytes:
    """
    Symmetric group-32 Q4_0 (ggml nibble layout for fast ARM64 NEON unpack):
    per block of 32 floats -> f16 scale (2B) + 16 packed bytes:
      byte[j] = ((q[j] + 8) & 0x0F) | (((q[j + 16] + 8) & 0x0F) << 4), for j in 0..16
    where q in [-8, +7] (stored as unsigned 0..15; decode = nibble - 8).
    """
    w = np.ascontiguousarray(w, dtype=np.float32)
    rows, cols = w.shape
    assert cols % GROUP_SIZE == 0, f"cols {cols} not multiple of {GROUP_SIZE}"
    nb = cols // GROUP_SIZE
    blocks = w.reshape(rows * nb, GROUP_SIZE)
    max_abs = np.max(np.abs(blocks), axis=1, keepdims=True)
    scales = np.where(max_abs > 1e-8, max_abs / 7.0, 1.0).astype(np.float16)
    scales_f32 = scales.astype(np.float32)
    q = np.clip(np.round(blocks / scales_f32), -8, 7).astype(np.int16)
    u = (q + 8).astype(np.uint8)
    packed = (u[:, :16] & 0x0F) | ((u[:, 16:] & 0x0F) << 4)

    out = np.empty((rows * nb, 18), dtype=np.uint8)
    out[:, :2] = scales.view(np.uint8).reshape(-1, 2)
    out[:, 2:] = packed
    return out.tobytes()


def pad64(buf: bytearray):
    rem = len(buf) % 64
    if rem:
        buf.extend(b"\x00" * (64 - rem))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("config")
    parser.add_argument("tokenizer", help="BPE tokenizer.json or nona_char_v1 vocabulary")
    parser.add_argument("pth")
    parser.add_argument("out")
    parser.add_argument("--char-vocab", help="override tokenizer with a nona_char_v1 vocabulary")
    args = parser.parse_args()
    cfg_path, pth_path, out_path = args.config, args.pth, args.out
    with open(args.char_vocab or args.tokenizer, encoding="utf-8") as f:
        vocab = json.load(f)
    is_char = vocab.get("format") == "nona_char_v1"
    if args.char_vocab and not is_char:
        parser.error("--char-vocab requires format nona_char_v1")
    t0 = time.time()

    with open(cfg_path, "r", encoding="utf-8") as f:
        cfg = json.load(f)

    vocab_size = int(cfg["vocab_size"])
    hidden_size = int(cfg["hidden_size"])
    intermediate_size = int(cfg["intermediate_size"])
    num_layers = int(cfg["num_hidden_layers"])
    num_heads = int(cfg["num_attention_heads"])
    num_kv_heads = int(cfg.get("num_key_value_heads", num_heads))
    head_dim = int(cfg.get("head_dim", hidden_size // num_heads))
    rms_norm_eps = float(cfg.get("rms_norm_eps", 1e-6))
    rope_theta = float(cfg.get("rope_theta", 1_000_000.0))
    bos_token_id = 1
    if is_char:
        if vocab["vocab_size"] != vocab_size:
            parser.error("character vocabulary size differs from model config")
        bos_token_id = int(cfg.get("bos_token_id", vocab.get("bos_id", 1)))
        if not 0 <= bos_token_id < vocab_size:
            parser.error("invalid BOS token")
        tok_blob = build_char_tokenizer_blob(vocab)
    else:
        tok_blob = build_tokenizer_blob(vocab)

    print(f"Loading PyTorch ZIP checkpoint (pure numpy): {pth_path}")
    sd = load_pth_zip_numpy(pth_path)
    print(f"Loaded {len(sd)} tensors in {time.time() - t0:.2f}s")

    has_qk_norm = "model.layers.0.self_attn.q_norm.weight" in sd
    flags = (FLAG_HAS_QK_NORM if has_qk_norm else 0) | FLAG_TIED_EMBED

    if is_char:
        flags |= FLAG_CHAR_TOKENIZER

    buf = bytearray(128)  # reserve 128-byte header

    tok_off = len(buf)
    buf.extend(tok_blob)
    tok_len = len(tok_blob)
    pad64(buf)

    embed_off = len(buf)
    emb_w = sd["model.embed_tokens.weight"]
    assert emb_w.shape == (vocab_size, hidden_size), f"embed shape {emb_w.shape}"
    buf.extend(quantize_q8_0(emb_w))
    pad64(buf)

    layers_off = len(buf)
    layer_stride = 0
    for li in range(num_layers):
        l_start = len(buf)
        pfx = f"model.layers.{li}"
        buf.extend(np.ascontiguousarray(sd[f"{pfx}.input_layernorm.weight"], dtype=np.float32).tobytes())
        buf.extend(np.ascontiguousarray(sd[f"{pfx}.post_attention_layernorm.weight"], dtype=np.float32).tobytes())
        if has_qk_norm:
            buf.extend(np.ascontiguousarray(sd[f"{pfx}.self_attn.q_norm.weight"], dtype=np.float32).tobytes())
            buf.extend(np.ascontiguousarray(sd[f"{pfx}.self_attn.k_norm.weight"], dtype=np.float32).tobytes())
        pad64(buf)

        for name, expected_shape in [
            ("self_attn.q_proj.weight", (num_heads * head_dim, hidden_size)),
            ("self_attn.k_proj.weight", (num_kv_heads * head_dim, hidden_size)),
            ("self_attn.v_proj.weight", (num_kv_heads * head_dim, hidden_size)),
            ("self_attn.o_proj.weight", (hidden_size, num_heads * head_dim)),
            ("mlp.gate_proj.weight", (intermediate_size, hidden_size)),
            ("mlp.up_proj.weight", (intermediate_size, hidden_size)),
            ("mlp.down_proj.weight", (hidden_size, intermediate_size)),
        ]:
            w = sd[f"{pfx}.{name}"]
            assert w.shape == expected_shape, f"{pfx}.{name}: {w.shape} != {expected_shape}"
            buf.extend(quantize_q4_0(w))
            pad64(buf)

        if li == 0:
            layer_stride = len(buf) - l_start
        else:
            assert len(buf) - l_start == layer_stride

    final_norm_off = len(buf)
    fn_w = sd["model.norm.weight"]
    assert fn_w.shape == (hidden_size,)
    buf.extend(np.ascontiguousarray(fn_w, dtype=np.float32).tobytes())
    pad64(buf)

    # Pack 128-byte header
    header = struct.pack(
        "<4sIIIIIIIIIIffQQQQQQ",
        NNLM_MAGIC,
        NNLM_VERSION,
        vocab_size,
        hidden_size,
        intermediate_size,
        num_layers,
        num_heads,
        num_kv_heads,
        head_dim,
        bos_token_id,
        flags,
        rms_norm_eps,
        rope_theta,
        tok_off,
        tok_len,
        embed_off,
        layers_off,
        layer_stride,
        final_norm_off,
    )
    assert len(header) <= 128
    buf[:len(header)] = header

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(buf)
    print(
        f"Built {out_path}: {len(buf)/1048576.0:.2f} MB "
        f"(layers={num_layers} H={hidden_size} FFN={intermediate_size} V={vocab_size} "
        f"layer_stride={layer_stride}) in {time.time() - t0:.2f}s"
    )


if __name__ == "__main__":
    main()
