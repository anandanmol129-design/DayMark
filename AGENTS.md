# DayMark Rules

- After completing code changes and verifying unit tests and debug/release builds pass cleanly, **automatically commit, push the current branch, and publish the next GitHub pre-release** using the `daymark-prerelease` skill without asking for confirmation first (unless the user explicitly asks not to commit or release yet).
- Always run emulator visual/smoke tests without clearing existing app data or seeded test fixtures on `Medium_Phone` (`files/today-widgets/`, tasks, habits).
