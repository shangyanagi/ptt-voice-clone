# Contributing

Thanks for your interest.

## Before you start

- Please open an issue to discuss significant changes before sending a large PR.
- Never commit secrets or private data: `minimax.json`, `ref/`, `samples/`, `models/` are ignored and must stay local.

## Development

```bash
pip install -r requirements.txt
python smoke_test.py          # basic checks (no network)
python smoke_test.py --net --asr   # optional: MiniMax + ASR checks
```

## Pull requests

1. Fork the repository and create a topic branch.
2. Keep changes focused; include a short description and test notes.
3. Make sure `python smoke_test.py` passes.
4. **Sign the CLA** ([CLA.md](CLA.md)): comment `I have read the CLA and I agree to its terms.` in the PR, or use the CLA Assistant check if enabled.

By submitting a pull request you agree to the Contributor License Agreement. This allows the maintainer to relicense contributions, including under commercial terms.
