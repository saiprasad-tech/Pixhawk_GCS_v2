# Contributing to Pixhawk GCS

Contributions are welcome: bug fixes, new features, tests, docs and flight reports.

## How to contribute

1. Fork the repository and create a branch for your change.
2. Build and test before opening a pull request:
   ```powershell
   .\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
   python -m pytest tools/tests companion/tests
   ```
3. Open a pull request describing what you changed and how you tested it.
   Say whether you used `tools/fake_vehicle.py`, ArduPilot SITL, or real hardware.

## Licence of contributions

By submitting a pull request, you agree that your contribution is licensed under the same terms
as the project ([LICENSE](LICENSE)): MIT with the Commons Clause (no selling), the
Attribution condition and the Share-Alike condition. Your authorship is kept in the git history.

## Safety

This software commands real aircraft. Changes to flight actions, failsafes, the virtual sticks
or the companion's follow controller must be tested in a simulator first, and described clearly
in the pull request.
