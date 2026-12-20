# Offline keyword spotting

Freeride ships the ARM64 files from [sherpa-onnx 2.0.4](https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar). The upstream SHA-256 is `1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc`. The local AAR omits other architectures. Its classes and ARM64 libraries are unchanged.

The [GigaSpeech English keyword model](https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2) has SHA-256 `f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a`. The three int8 ONNX files in this archive are renamed to encoder.onnx, decoder.onnx and joiner.onnx under `src/main/assets/wake` alongside tokens.txt. The runtime and model use Apache 2.0. ONNX Runtime uses MIT. See the bundled [license files](../src/main/assets/licenses/).

scores.txt contains the unigram scores from bpe.model in token ID order. WakeNames encodes the saved English name and prepends HEY at runtime. The default accepts the single word and split pronunciations. HEY FREE RIGHT is a competing phrase that resets the recognizer without activating Freeride. Test both target pronunciations and near misses before changing the thresholds.

To test on a phone, turn on airplane mode, enable listening, say “Hey Freeride” and listen for the chime. Cancel the session prompt and repeat. Move the app to the background, repeat and check for a notification. Turn off listening and verify the microphone indicator clears. Actual AI sessions require connectivity and a provider key.
