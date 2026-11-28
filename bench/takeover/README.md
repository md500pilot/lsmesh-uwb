# On-phone controller selection

Use a Windows bench with authorized USB-connected handsets, Python 3.10 or newer, and a PC allowed to restart its local ADB server. Set `LSMESH_ADB` if ADB is outside PATH. Set `LSMESH_S21_SERIAL`, `LSMESH_S22_SERIAL`, `LSMESH_FOLD3_SERIAL`, and `LSMESH_S26_SERIAL` to the serials listed by your local ADB. The scripts check each handset model before starting.

```text
python bench/takeover/raw_handoff.py --offline-election --distance-only-baseline --distance-only-successor
python bench/takeover/raw_handoff.py --offline-election --distance-only-baseline --distance-only-successor --fold-keeper
```

The first case favors the S22 and the second favors Fold3. Retain the first run’s evidence before running a second case. The S21 timer stops the initial controller locally. ADB is unavailable during the election and the Samsung USB modem ports present on the bench are exclusively reserved. The devices pick a successor from the shared roster and validate recovery with on-phone ranging reports. Captures land in the ignored local `bench/takeover/results/` directory. Each run uses a newly generated bench key.
