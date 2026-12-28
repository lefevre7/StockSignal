# On-device AI models hosted here (Git LFS)

StockSignal downloads one of three models for its AI score (Settings → AI model). Gemma 4 E2B comes from Hugging Face
(`litert-community/gemma-4-E2B-it-litert-lm`; at 2.6 GB it is too big for Git LFS on GitHub Free). The two Bonsai files
below are hosted here and downloaded from this commit through `media.githubusercontent.com`
(`LocalModelSpec.BONSAI_2_2B` / `BONSAI_2_4B` pin their size and SHA-256).

| File | Bytes | SHA-256 |
|---|---|---|
| `bonsai2-2b-int2-cpu-4k.litertlm` | 519,426,592 | `261d7ef5488820d95c13c98da15dedc62980334fb6e9afe08fa33c817cf372f4` |
| `bonsai2-4b-int2-cpu-4k.litertlm` | 1,151,270,624 | `a0fe748407853d0ca7b7f82e03c6d75c5a111279dbccdf0e51ac41524dd8b2fe` |

- **What they are:** Prism ML's Ternary Bonsai 2 2B and 4B (built from Qwen3.5-2B and Qwen3.5-4B), converted to
  LiteRT-LM's `.litertlm` format with their ternary weights copied exactly: every weight is −1, 0 or +1 times Prism ML's
  own fp16 scale for its group of 128, stored as 2-bit codes. Nothing was requantized or fine-tuned; the conversion was
  checked weight by weight against Prism ML's MLX packs (`prism-ml/Ternary-Bonsai-2-2B-mlx-2bit` at `1c6cbae2`,
  `prism-ml/Ternary-Bonsai-2-4B-mlx-2bit`). Text only (the vision part is left out), 4,096-token context.
- **They need our LiteRT-LM build** (`:litertlm`, see `litertlm/VENDORED.md`): Google's LiteRT-LM releases run 2-bit
  weights only through a slow reference kernel on the CPU and not at all on the GPU.
- **License:** Apache-2.0 (`LICENSE-bonsai2`). Created using Bonsai by Prism ML; see `NOTICE-bonsai2-2b.txt` and
  `NOTICE-bonsai2-4b.txt`. The only change from Prism ML's release is the file format.
- **Download limits:** GitHub Free includes 10 GiB of Git LFS downloads a month (about 19 downloads of the 2B or 8 of
  the 4B); the owner chose this over a GitHub Release (answer 52B, 2026-12-28).
- **Measured on a Galaxy S21 FE (Snapdragon 888, 6 GB), 2026-12-14 and 2026-12-28:** 2B on the GPU 225 / 10.3 tokens a
  second (reading the prompt / writing the answer), 1.14 GB peak; on the CPU 22.8 / 6.7, 1.19 GB. 4B on the GPU 86 / 9.4,
  2.04 GB; on the CPU 17 / 5.6, 1.8–1.9 GB. Correct on the 30 app-shaped tests (thinking off): 2B 83%, 4B 90%
  (Gemma 4 E2B 93%). Details: `gemma-lab/bonsai2/docs/RESULTS.md` (not in this repo).
