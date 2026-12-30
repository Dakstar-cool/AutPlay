# Optional audio acceleration

The acquisition code uses `frame_energies` and `best_lag` to locate possible
repeats. The server uses `decode_words` and `best_shift` to align Chromaprint
fingerprints. Python makes all acceptance decisions, including the final
correlation, duration, similarity and playback checks.

Both Dockerfiles build this crate with the committed Cargo.lock and copy the
extension into the runtime environment. For local development, use a separate
environment with the application's dependencies. With Rust 1.85+ and a linker
installed, run these commands from the repository root in that environment.

```sh
python -m pip install ./tools/local_music_acquisition/native
python -c "import autplay_audio_native as n; print(n.__file__)"
```

Run the corresponding tests with the same interpreter.

```sh
python -m pytest tools/local_music_acquisition/tests/test_native_audio.py
python -m pytest server/tests/test_recording_upgrade.py
```

The Python implementations run automatically when the module is absent.
Tests that compare both implementations require the module and skip without
it. A broken or incompatible installation fails on import. Rebuild the wheel
after changing the Rust interface.

## Recording checks during Vault recovery

The [1.1.12 recovery tool](../../recover_vault.py) calls the server's
[recording comparison](../../../server/src/autplay/domain/recording_upgrade.py)
when checking an existing file against eligible recordings. The extension
can accelerate fingerprint alignment. The server still checks the receipt,
the recording version and the duration before accepting a match.
[Vault recovery](../../../docs/operations/VAULT_RECOVERY.md) starts in
read-only mode and leaves ambiguous versions for review. QA167 similarity
scores are never used as recording identifiers.
